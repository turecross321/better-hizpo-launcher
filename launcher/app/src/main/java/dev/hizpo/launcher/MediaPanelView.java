package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.ContentUris;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.media.MediaMetadataRetriever;
import android.media.ThumbnailUtils;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.LruCache;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ListView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** The music (now playing card and track list) and video (list with thumbnails) library. Cinema mode is CinemaView. */
final class MediaPanelView extends FrameLayout implements Theme.Themed {
    interface Actions {
        void play(boolean video, int index);
        default void toggle() {}
        default void next() {}
        default void prev() {}
        default void toggle(boolean video) { toggle(); }
        default void next(boolean video) { next(); }
        default void prev(boolean video) { prev(); }
        void seek(int ms);
    }

    private static final Pattern EXTENSION = Pattern.compile("\\.(mp3|m4a|aac|flac|wav|ogg|opus|mp4|mkv|avi|mov|webm)$",
            Pattern.CASE_INSENSITIVE);
    private static final int[][] ART = {{0xFF007AFF, 0xFF5856D6}, {0xFF34C759, 0xFF007AFF},
            {0xFF5856D6, 0xFFAF52DE}, {0xFFFF9500, 0xFFFF3B30}};

    static String cleanTitle(String raw, String fallback) {
        String s = raw == null || raw.isEmpty() ? fallback : raw;
        return EXTENSION.matcher(s).replaceAll("");
    }

    /** The seek bar's touch area; its track is drawn thin in the middle of it. */
    private static final int SEEK_H = 52;
    private static final int MUSIC_ROW_H = 74;
    private static final int VIDEO_ROW_H = 84;
    private static final int THUMB_W = 100, THUMB_H = 56;
    private static final float THUMB_R = 10f;
    private static final int THUMB_CACHE_MAX = 48;
    private static final int LIST_CLIP_INSET_V = 6;
    private static final long ENTER_QUIET_MS = 320L;

    private final Actions actions;
    private final NowCard now;
    private final FrameLayout listCard;
    private final FrameLayout listClip;
    private final ListView list;
    private final HighlightPill highlight;
    private final Btn resumeBtn;
    private final CardDrawable listBg = new CardDrawable(22).noShadow();
    private final Paint emptyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF emptyRect = new RectF();
    private final Drawable emptyMusicIcon, emptyVideoIcon, rowVideoPlaceholder;
    private final TextPaint heading = Ui.text(Ui.BOLD, 22, -.02f), count = Ui.text(Ui.REGULAR, 13.5f),
            empty = Ui.text(Ui.BOLD, 16), emptySub = Ui.text(Ui.REGULAR, 13.5f),
            resumeText = Ui.text(Ui.BOLD, 13f);
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private ExecutorService thumbExec;
    private final LruCache<String, Bitmap> thumbCache = new LruCache<>(THUMB_CACHE_MAX);
    private final Set<String> thumbLoading = new HashSet<>();
    private final Set<String> thumbFailed = new HashSet<>();
    private final List<LocalMedia.Item> deferredThumbs = new ArrayList<>();
    private final Set<String> deferredThumbPaths = new HashSet<>();
    private long enterQuietUntilMs;
    private final Runnable flushDeferredThumbs = this::runFlushDeferredThumbs;
    private final ValueAnimator highlightAnim = ValueAnimator.ofFloat(0f, 1f);

    private List<LocalMedia.Item> items = Collections.emptyList();
    private LocalMedia.State state = LocalMedia.State.EMPTY;
    private boolean video, loaded;
    private int activeIndex = -1;
    private boolean activePlaying;
    private String resumeVideoPath = "";
    private long resumeVideoPosMs;
    private long resumeVideoDurMs;
    private Theme theme = Theme.DAY;
    private int listX = 408, listW = 508;
    private boolean highlightVisible;
    private float hlY, hlFromY, hlToY, hlAlpha, hlFromAlpha, hlToAlpha, hlK = 1f;
    private boolean scrollAnchorValid;
    private int scrollAnchorPos, scrollAnchorTop;
    private int lastHighlightModeH = MUSIC_ROW_H;
    private boolean resumeBtnVisible;
    private int resumeBtnW = 146;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View convert, ViewGroup parent) {
            TrackRow row = convert instanceof TrackRow ? (TrackRow) convert : new TrackRow(parent.getContext());
            LocalMedia.Item item = items.get(i);
            boolean active = i == activeIndex;
            Bitmap thumb = video ? requestVideoThumb(item) : null;
            float resumeFrac = video ? resumeFractionFor(item) : 0f;
            String statusText = video ? videoStatusFor(item, active, active && activePlaying, resumeFrac) : "";
            boolean thumbPending = video && thumb == null && !item.path.isEmpty() && thumbLoading.contains(item.path);
            row.bind(i, item, video, active, active && activePlaying, active || i - 1 == activeIndex,
                    parent.getWidth() > 0 ? parent.getWidth() : listW, theme,
                    thumb, thumbPending, rowVideoPlaceholder, resumeFrac, statusText);
            return row;
        }
    };

    MediaPanelView(Context c, Actions a) {
        super(c);
        actions = a;
        setWillNotDraw(false);
        setClipChildren(false);
        emptyMusicIcon = c.getDrawable(R.drawable.ic_music).mutate();
        emptyVideoIcon = c.getDrawable(R.drawable.ic_video).mutate();
        rowVideoPlaceholder = c.getDrawable(R.drawable.ic_video).mutate();
        empty.setTextAlign(Paint.Align.CENTER);
        emptySub.setTextAlign(Paint.Align.CENTER);

        now = Ui.place(this, new NowCard(c), 20, 16, 372, 568);
        listCard = new FrameLayout(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        listCard.setClipChildren(true);
        listCard.setBackground(listBg);

        // Inset rectangular scissor clip avoids a 470K px rounded clipToOutline/saveLayer FBO on PowerVR GE8300.
        listClip = new FrameLayout(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        listClip.setClipChildren(true);
        listClip.setClipToPadding(true);
        FrameLayout.LayoutParams clipLp = new FrameLayout.LayoutParams(-1, -1);
        clipLp.topMargin = LIST_CLIP_INSET_V;
        clipLp.bottomMargin = LIST_CLIP_INSET_V;
        listCard.addView(listClip, clipLp);

        highlight = new HighlightPill(c);
        highlight.setVisibility(GONE);
        highlight.setAlpha(0f);
        listClip.addView(highlight, new FrameLayout.LayoutParams(-1, MUSIC_ROW_H));

        highlightAnim.setDuration(240L);
        highlightAnim.setInterpolator(Ui.OUT);
        highlightAnim.addUpdateListener(anim -> {
            hlK = (float) anim.getAnimatedValue();
            hlY = hlFromY + (hlToY - hlFromY) * hlK;
            hlAlpha = hlFromAlpha + (hlToAlpha - hlFromAlpha) * hlK;
            highlight.setTranslationY(hlY);
            highlight.setAlpha(hlAlpha);
        });
        highlightAnim.addListener(new AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(Animator animation) {
                hlK = 1f;
                hlY = hlToY;
                hlAlpha = hlToAlpha;
                if (!highlightVisible && hlToAlpha <= 0.001f) {
                    highlight.setVisibility(GONE);
                }
            }
        });

        list = new ListView(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        list.setDivider(null);
        list.setSelector(new ColorDrawable(0));
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> onRowClicked(i));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) { }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                View anchor = list.getChildAt(0);
                int top = anchor != null ? anchor.getTop() : 0;
                boolean actuallyScrolled = !scrollAnchorValid || first != scrollAnchorPos || top != scrollAnchorTop;
                scrollAnchorValid = true;
                scrollAnchorPos = first;
                scrollAnchorTop = top;
                if (!actuallyScrolled) return;
                if (activeIndex >= 0 && highlightVisible) {
                    float targetY = rowTop(activeIndex);
                    if (highlightAnim.isRunning()) {
                        float dy = targetY - hlToY;
                        hlFromY += dy;
                        hlToY = targetY;
                        hlY = hlFromY + (hlToY - hlFromY) * hlK;
                        highlight.setTranslationY(hlY);
                    } else if (highlight.getVisibility() == VISIBLE) {
                        hlY = hlToY = targetY;
                        highlight.setTranslationY(targetY);
                    }
                }
            }
        });
        listClip.addView(list, new FrameLayout.LayoutParams(-1, -1));
        Ui.place(this, listCard, listX, 59, listW, 525);

        resumeBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_play, 18)
                .label("Resume", resumeText).gap(6).radius(16), 770, 14, 146, 34);
        resumeBtn.setContentDescription("Resume last video");
        resumeBtn.setVisibility(GONE);
        resumeBtn.setOnClickListener(v -> actions.toggle(true));

        applyTheme(theme);
    }

    private void onRowClicked(int i) {
        if (i < 0 || i >= items.size()) return;
        if (video) {
            LocalMedia.Item item = items.get(i);
            boolean activePaused = i == activeIndex && !activePlaying;
            boolean savedMatch = resumeVideoPosMs >= 2000L && item.path.equals(resumeVideoPath)
                    && !(i == activeIndex && activePlaying);
            if (activePaused || savedMatch) {
                actions.toggle(true);
                return;
            }
        }
        actions.play(video, i);
    }

    private int rowHeight() {
        return video ? VIDEO_ROW_H : MUSIC_ROW_H;
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    /** kind: music or video; the list is filled by setItems. */
    void open(boolean video) {
        open(video, null);
    }

    /** kind: music or video, optionally seeded with cached items so the first tab switch never flashes empty. */
    void open(boolean video, List<LocalMedia.Item> initialItems) {
        open(video, initialItems, state);
    }

    /** kind: music or video, seeded with cached items and current player state in a single pass. */
    void open(boolean video, List<LocalMedia.Item> initialItems, LocalMedia.State initialState) {
        open(video, initialItems, initialState, isShown());
    }

    /** kind: music or video, seeded with cached items and player state, controlling whether mode switch animates. */
    void open(boolean video, List<LocalMedia.Item> initialItems, LocalMedia.State initialState,
              boolean allowModeAnim) {
        if (initialState != null) this.state = initialState;
        boolean modeChanged = this.video != video;
        this.video = video;
        if (!allowModeAnim) {
            enterQuietUntilMs = SystemClock.uptimeMillis() + ENTER_QUIET_MS;
        } else if (modeChanged) {
            enterQuietUntilMs = Math.max(enterQuietUntilMs, SystemClock.uptimeMillis() + 260L);
        }
        mainHandler.removeCallbacks(flushDeferredThumbs);
        deferredThumbs.clear();
        deferredThumbPaths.clear();
        refreshResumeCache();
        if (modeChanged || lastHighlightModeH != rowHeight()) {
            lastHighlightModeH = rowHeight();
            ViewGroup.LayoutParams hlLp = highlight.getLayoutParams();
            if (hlLp != null && hlLp.height != lastHighlightModeH) {
                hlLp.height = lastHighlightModeH;
                highlight.setLayoutParams(hlLp);
            }
        }
        List<LocalMedia.Item> next = initialItems != null ? initialItems : Collections.emptyList();
        boolean nextLoaded = initialItems != null;
        boolean itemsChanged = modeChanged || loaded != nextLoaded || !sameItems(items, next);
        items = next;
        loaded = nextLoaded;
        if (modeChanged) {
            scrollAnchorValid = false;
            activeIndex = -1;
            activePlaying = false;
            highlightAnim.cancel();
            highlightVisible = false;
            highlight.setVisibility(GONE);
            highlight.setAlpha(0f);
        }
        // Update active index before notifyDataSetChanged so ListView binds rows once with final state.
        applyState(!itemsChanged, modeChanged);
        if (itemsChanged) adapter.notifyDataSetChanged();
        if (video) now.cancelSwap();
        else if (initialState != null) now.update(initialState, false);
        boolean animateMode = modeChanged && allowModeAnim && isShown();
        if (animateMode) {
            if (video) Ui.slideOut(now, -16f, 0f, Ui.DUR_FAST);
            else Ui.slideIn(now, -16f, 0f, Ui.DUR_MEDIUM);
        } else {
            Ui.cancelAnim(now);
            now.setAlpha(1f);
            now.setTranslationX(0f);
            now.setVisibility(video ? GONE : VISIBLE);
        }
        int prevX = listX;
        listX = video ? 20 : 408;
        listW = video ? 896 : 508;
        Ui.move(listCard, listX, 59, listW, 525);
        if (animateMode && prevX != listX) {
            Ui.glideIn(listCard, 1f, video ? 14f : -14f, Ui.DUR_MEDIUM);
        } else {
            Ui.cancelAnim(listCard);
            listCard.setAlpha(1f);
            listCard.setTranslationX(0f);
        }
        updateResumeButton(animateMode);
        invalidate();
    }

    private boolean isEnterQuiet() {
        return SystemClock.uptimeMillis() < enterQuietUntilMs;
    }

    private boolean allowRowAnim() {
        return isShown() && !isEnterQuiet() && getAlpha() >= 0.99f;
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (changedView != this) return;
        if (visibility == VISIBLE) {
            enterQuietUntilMs = SystemClock.uptimeMillis() + ENTER_QUIET_MS;
            if (!deferredThumbs.isEmpty()) {
                mainHandler.removeCallbacks(flushDeferredThumbs);
                mainHandler.postDelayed(flushDeferredThumbs, ENTER_QUIET_MS + 16L);
            }
        } else {
            mainHandler.removeCallbacks(flushDeferredThumbs);
            deferredThumbs.clear();
            deferredThumbPaths.clear();
            highlightAnim.cancel();
            now.cancelSwap();
        }
    }

    private static boolean sameItems(List<LocalMedia.Item> a, List<LocalMedia.Item> b) {
        if (a == b) return true;
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0, n = a.size(); i < n; i++) {
            LocalMedia.Item x = a.get(i), y = b.get(i);
            if (x.id != y.id || x.durationMs != y.durationMs
                    || x.width != y.width || x.height != y.height
                    || !x.path.equals(y.path) || !x.title.equals(y.title)
                    || !x.folder.equals(y.folder)) {
                return false;
            }
        }
        return true;
    }

    void setItems(boolean forVideo, List<LocalMedia.Item> list) {
        if (forVideo != video) return;
        List<LocalMedia.Item> next = list != null ? list : Collections.emptyList();
        if (loaded && sameItems(items, next)) return;
        items = next;
        loaded = true;
        applyState(false, false);
        adapter.notifyDataSetChanged();
        updateResumeButton(isShown());
        invalidate();
    }

    void update(LocalMedia.State s) {
        state = s;
        refreshResumeCache();
        applyState(true, false);
        if (!video) now.update(s, false);
        else updateResumeButton(isShown());
    }

    private void refreshResumeCache() {
        if ("video".equals(state.kind) && !state.path.isEmpty()) {
            resumeVideoPath = state.path;
            resumeVideoPosMs = Math.max(0L, state.positionMs);
            resumeVideoDurMs = Math.max(0L, state.durationMs);
            return;
        }
        Context c = getContext();
        if (c == null) return;
        SharedPreferences prefs = c.getSharedPreferences("home", Context.MODE_PRIVATE);
        resumeVideoPath = prefs.getString(LocalMedia.PREF_LAST_VIDEO_PATH, "");
        resumeVideoPosMs = Math.max(0L, prefs.getInt(LocalMedia.PREF_LAST_VIDEO_POS, 0));
        resumeVideoDurMs = 0L;
    }

    private void updateResumeButton(boolean animate) {
        boolean show = false;
        long pos = 0L;
        if (video && !items.isEmpty() && !activePlaying && resumeVideoPosMs >= 2000L && !resumeVideoPath.isEmpty()) {
            for (int i = 0; i < items.size(); i++) {
                LocalMedia.Item it = items.get(i);
                if (resumeVideoPath.equals(it.path)) {
                    long dur = it.durationMs > 0 ? it.durationMs : resumeVideoDurMs;
                    if (dur <= 0 || resumeVideoPosMs < dur - 2000L) {
                        show = true;
                        pos = resumeVideoPosMs;
                    }
                    break;
                }
            }
        }
        if (show) {
            String lbl = "Resume \u00b7 " + Ui.duration(pos);
            resumeBtn.label(lbl);
            resumeBtnW = Math.max(124, Math.min(184, Math.round(resumeText.measureText(lbl) + 52)));
            Ui.move(resumeBtn, listX + listW - resumeBtnW, 14, resumeBtnW, 34);
        }
        if (show == resumeBtnVisible) return;
        resumeBtnVisible = show;
        if (!animate || !isShown() || isEnterQuiet()) {
            Ui.cancelAnim(resumeBtn);
            resumeBtn.setAlpha(1f);
            resumeBtn.setScaleX(1f);
            resumeBtn.setScaleY(1f);
            resumeBtn.setTranslationY(0f);
            resumeBtn.setVisibility(show ? VISIBLE : GONE);
        } else if (show) {
            Ui.popIn(resumeBtn, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(resumeBtn, Ui.DUR_FAST);
        }
        invalidate(listX, 0, listX + listW, 56);
    }

    private float resumeFractionFor(LocalMedia.Item item) {
        if (item == null || item.durationMs <= 0 || !item.path.equals(resumeVideoPath)) return 0f;
        if (resumeVideoPosMs < 1500L) return 0f;
        return Ui.clamp(resumeVideoPosMs / (float) item.durationMs, 0.04f, 1f);
    }

    private String videoStatusFor(LocalMedia.Item item, boolean active, boolean playing, float resumeFrac) {
        if (active) {
            if (playing) return "Playing";
            if (resumeVideoPosMs >= 1500L) return "Paused \u00b7 " + Ui.duration(resumeVideoPosMs);
            return "Paused";
        }
        if (resumeFrac > 0f && item.path.equals(resumeVideoPath)) {
            return "Resume " + Ui.duration(resumeVideoPosMs);
        }
        return "";
    }

    private void applyState(boolean refreshVisibleRows, boolean snapHighlight) {
        String kind = video ? "video" : "audio";
        int idx = -1;
        if (state.kind.equals(kind)) {
            for (int i = 0; i < items.size(); i++) {
                LocalMedia.Item item = items.get(i);
                if (!state.path.isEmpty() ? state.path.equals(item.path) : state.index == i) {
                    idx = i;
                    break;
                }
            }
        }
        boolean playing = idx >= 0 && state.playing;
        boolean stateChanged = idx != activeIndex || playing != activePlaying;
        boolean needHighlightMove = idx != activeIndex;
        activeIndex = idx;
        activePlaying = playing;
        if (refreshVisibleRows && (stateChanged || (video && idx >= 0))) {
            rebindVisibleRows();
        }
        if (needHighlightMove || (snapHighlight && idx >= 0)) {
            moveHighlight(needHighlightMove ? (snapHighlight ? -1 : 0) : idx, idx, snapHighlight);
        }
    }

    private void rebindVisibleRows() {
        int first = list.getFirstVisiblePosition();
        int width = list.getWidth() > 0 ? list.getWidth() : listW;
        for (int c = 0, n = list.getChildCount(); c < n; c++) {
            View child = list.getChildAt(c);
            int pos = first + c;
            if (child instanceof TrackRow && pos >= 0 && pos < items.size()) {
                LocalMedia.Item item = items.get(pos);
                boolean active = pos == activeIndex;
                Bitmap thumb = video ? requestVideoThumb(item) : null;
                float resumeFrac = video ? resumeFractionFor(item) : 0f;
                String statusText = video ? videoStatusFor(item, active, active && activePlaying, resumeFrac) : "";
                boolean thumbPending = video && thumb == null && !item.path.isEmpty() && thumbLoading.contains(item.path);
                ((TrackRow) child).bind(pos, item, video, active, active && activePlaying,
                        active || pos - 1 == activeIndex, width, theme,
                        thumb, thumbPending, rowVideoPlaceholder, resumeFrac, statusText);
            }
        }
    }

    private float rowTop(int idx) {
        int first = list.getFirstVisiblePosition();
        View child = list.getChildAt(idx - first);
        if (child != null) return child.getTop();
        View anchor = list.getChildAt(0);
        int base = anchor != null ? anchor.getTop() : 0;
        return base + (idx - first) * (float) rowHeight();
    }

    private void moveHighlight(int from, int to, boolean forceSnap) {
        if (to < 0) {
            highlightVisible = false;
            if (highlight.getVisibility() != VISIBLE) {
                highlightAnim.cancel();
                hlAlpha = 0f;
                return;
            }
            if (!isShown() || forceSnap) {
                highlightAnim.cancel();
                hlAlpha = hlToAlpha = 0f;
                highlight.setAlpha(0f);
                highlight.setVisibility(GONE);
                return;
            }
            highlightAnim.cancel();
            hlFromY = hlY;
            hlToY = hlY;
            hlFromAlpha = hlAlpha;
            hlToAlpha = 0f;
            hlK = 0f;
            highlightAnim.setDuration(160L);
            highlightAnim.setInterpolator(Ui.IN);
            highlightAnim.start();
            return;
        }
        Runnable applyTarget = () -> {
            if (activeIndex != to) return;
            float targetY = rowTop(to);
            boolean animate = isShown() && !forceSnap;
            boolean wasVisible = highlightVisible && highlight.getVisibility() == VISIBLE;
            highlightVisible = true;
            if (!wasVisible || from < 0 || !animate) {
                highlightAnim.cancel();
                hlFromY = hlToY = hlY = targetY;
                highlight.setTranslationY(targetY);
                highlight.setVisibility(VISIBLE);
                if (animate) {
                    hlFromAlpha = 0f;
                    hlToAlpha = 1f;
                    hlAlpha = 0f;
                    hlK = 0f;
                    highlight.setAlpha(0f);
                    highlightAnim.setDuration(200L);
                    highlightAnim.setInterpolator(Ui.OUT);
                    highlightAnim.start();
                } else {
                    hlFromAlpha = hlToAlpha = hlAlpha = 1f;
                    hlK = 1f;
                    highlight.setAlpha(1f);
                }
            } else {
                float curY = highlightAnim.isRunning() ? hlY : highlight.getTranslationY();
                float curA = highlightAnim.isRunning() ? hlAlpha : highlight.getAlpha();
                highlightAnim.cancel();
                hlFromY = curY;
                hlToY = targetY;
                hlFromAlpha = curA;
                hlToAlpha = 1f;
                hlK = 0f;
                highlight.setVisibility(VISIBLE);
                highlightAnim.setDuration(240L);
                highlightAnim.setInterpolator(Ui.OUT);
                highlightAnim.start();
            }
        };
        if (list.getChildCount() == 0 || list.isLayoutRequested()) {
            list.post(applyTarget);
        } else {
            applyTarget.run();
        }
    }

    private ExecutorService ensureThumbExec() {
        if (thumbExec == null || thumbExec.isShutdown()) {
            thumbExec = Executors.newFixedThreadPool(2, r -> {
                Thread t = new Thread(() -> {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                    r.run();
                }, "VideoThumb");
                t.setDaemon(true);
                return t;
            });
        }
        return thumbExec;
    }

    /**
     * Pre-decodes and pre-uploads the first visible video thumbnails while idle so the first tap on
     * Video displays cached GPU-warmed bitmaps immediately with zero decoder/upload stalls mid-transition.
     */
    void prewarmVideoThumbs(List<LocalMedia.Item> videoItems, Handler targetUi, BooleanSupplier alive) {
        prewarmVideoThumbs(videoItems, targetUi, alive, null);
    }

    void prewarmVideoThumbs(List<LocalMedia.Item> videoItems, Handler targetUi, BooleanSupplier alive,
                            BooleanSupplier paused) {
        if (videoItems == null || videoItems.isEmpty() || !isAttachedToWindow()) return;
        int limit = Math.min(videoItems.size(), 8);
        List<LocalMedia.Item> toDecode = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            LocalMedia.Item it = videoItems.get(i);
            if (it == null || it.path.isEmpty()) continue;
            Bitmap cached = thumbCache.get(it.path);
            if (cached != null && !cached.isRecycled()) continue;
            if (thumbFailed.contains(it.path) || !thumbLoading.add(it.path)) continue;
            toDecode.add(it);
        }
        if (toDecode.isEmpty()) return;
        final Context app = getContext().getApplicationContext();
        final Handler uiOut = targetUi != null ? targetUi : mainHandler;
        ensureThumbExec().execute(() -> {
            for (int i = 0; i < toDecode.size(); i++) {
                if (alive != null && !alive.getAsBoolean()) break;
                LocalMedia.Item item = toDecode.get(i);
                Bitmap ready = decodeVideoThumb(app, item.id, item.path);
                uiOut.post(() -> {
                    thumbLoading.remove(item.path);
                    if (!isAttachedToWindow() || (alive != null && !alive.getAsBoolean())) {
                        if (ready != null && !ready.isRecycled()) ready.recycle();
                        return;
                    }
                    if (ready != null) {
                        thumbCache.put(item.path, ready);
                        if (video && getVisibility() == VISIBLE) {
                            notifyRowThumbReady(item.path, ready);
                        } else if (paused == null || !paused.getAsBoolean()) {
                            ready.prepareToDraw();
                        }
                    } else {
                        if (thumbFailed.size() > 256) thumbFailed.clear();
                        thumbFailed.add(item.path);
                    }
                });
            }
            // Clear any remaining loading flags if aborted early
            uiOut.post(() -> {
                for (int i = 0; i < toDecode.size(); i++) {
                    thumbLoading.remove(toDecode.get(i).path);
                }
            });
        });
    }

    private void runFlushDeferredThumbs() {
        if (!isAttachedToWindow() || !video || getVisibility() != VISIBLE) {
            deferredThumbs.clear();
            deferredThumbPaths.clear();
            return;
        }
        if (isEnterQuiet()) {
            long delay = Math.max(16L, enterQuietUntilMs - SystemClock.uptimeMillis() + 16L);
            mainHandler.postDelayed(flushDeferredThumbs, delay);
            return;
        }
        if (deferredThumbs.isEmpty()) return;
        List<LocalMedia.Item> batch = new ArrayList<>(deferredThumbs);
        deferredThumbs.clear();
        deferredThumbPaths.clear();
        boolean startedAny = false;
        for (int i = 0; i < batch.size(); i++) {
            LocalMedia.Item item = batch.get(i);
            Bitmap cached = thumbCache.get(item.path);
            if (cached != null && !cached.isRecycled()) {
                notifyRowThumbReady(item.path, cached);
                continue;
            }
            if (thumbFailed.contains(item.path) || !thumbLoading.add(item.path)) continue;
            startVideoThumbDecode(item);
            startedAny = true;
        }
        if (startedAny) rebindVisibleRows();
    }

    private Bitmap requestVideoThumb(LocalMedia.Item item) {
        if (item == null || item.path.isEmpty()) return null;
        Bitmap cached = thumbCache.get(item.path);
        if (cached != null && !cached.isRecycled()) return cached;
        if (thumbFailed.contains(item.path) || thumbLoading.contains(item.path)) return null;
        if (isEnterQuiet() || getVisibility() != VISIBLE) {
            if (getVisibility() == VISIBLE && deferredThumbPaths.add(item.path)) {
                deferredThumbs.add(item);
                mainHandler.removeCallbacks(flushDeferredThumbs);
                long delay = Math.max(16L, enterQuietUntilMs - SystemClock.uptimeMillis() + 16L);
                mainHandler.postDelayed(flushDeferredThumbs, delay);
            }
            return null;
        }
        if (!thumbLoading.add(item.path)) return null;
        startVideoThumbDecode(item);
        return null;
    }

    private void startVideoThumbDecode(LocalMedia.Item item) {
        final Context app = getContext().getApplicationContext();
        final String path = item.path;
        final long id = item.id;
        ensureThumbExec().execute(() -> {
            Bitmap ready = decodeVideoThumb(app, id, path);
            mainHandler.post(() -> {
                thumbLoading.remove(path);
                if (!isAttachedToWindow()) {
                    if (ready != null && !ready.isRecycled()) ready.recycle();
                    return;
                }
                if (ready != null) {
                    thumbCache.put(path, ready);
                    notifyRowThumbReady(path, ready);
                } else {
                    if (thumbFailed.size() > 256) thumbFailed.clear();
                    thumbFailed.add(path);
                    notifyRowThumbFailed(path);
                }
            });
        });
    }

    private void notifyRowThumbReady(String path, Bitmap bmp) {
        if (!video) return;
        for (int i = 0, n = list.getChildCount(); i < n; i++) {
            View child = list.getChildAt(i);
            if (child instanceof TrackRow) {
                ((TrackRow) child).onThumbLoaded(path, bmp);
            }
        }
    }

    private void notifyRowThumbFailed(String path) {
        if (!video) return;
        for (int i = 0, n = list.getChildCount(); i < n; i++) {
            View child = list.getChildAt(i);
            if (child instanceof TrackRow) {
                ((TrackRow) child).onThumbFailed(path);
            }
        }
    }

    private static Bitmap decodeVideoThumb(Context app, long id, String path) {
        Bitmap raw = null;
        if (Build.VERSION.SDK_INT >= 29 && id > 0) {
            try {
                raw = app.getContentResolver().loadThumbnail(
                        ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                        new Size(THUMB_W * 2, THUMB_H * 2), null);
            } catch (Exception | OutOfMemoryError ignored) { }
        }
        if (raw == null && id > 0) {
            try {
                @SuppressWarnings("deprecation")
                Bitmap ms = MediaStore.Video.Thumbnails.getThumbnail(
                        app.getContentResolver(), id, MediaStore.Video.Thumbnails.MINI_KIND, null);
                raw = ms;
            } catch (Exception | OutOfMemoryError ignored) { }
        }
        if (raw == null) {
            MediaMetadataRetriever r = new MediaMetadataRetriever();
            try {
                r.setDataSource(path);
                if (Build.VERSION.SDK_INT >= 27) {
                    raw = r.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                            THUMB_W * 2, THUMB_H * 2);
                }
                if (raw == null) {
                    raw = r.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                }
            } catch (RuntimeException | OutOfMemoryError ignored) {
            } finally {
                try { r.release(); } catch (Exception ignored) { }
            }
        }
        if (raw == null) {
            try {
                @SuppressWarnings("deprecation")
                Bitmap tu = ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND);
                raw = tu;
            } catch (Exception | OutOfMemoryError ignored) { }
        }
        if (raw == null || raw.isRecycled() || raw.getWidth() <= 0 || raw.getHeight() <= 0) return null;
        Bitmap cropped = centerCropThumb(raw, THUMB_W, THUMB_H);
        if (cropped != raw) raw.recycle();
        if (cropped == null) return null;
        Bitmap rounded = Ui.roundCorners(cropped, THUMB_R);
        if (rounded != null && !rounded.isRecycled()) rounded.prepareToDraw();
        return rounded;
    }

    private static Bitmap centerCropThumb(Bitmap src, int dstW, int dstH) {
        int sw = src.getWidth(), sh = src.getHeight();
        if (sw <= 0 || sh <= 0) return null;
        float scale = Math.max(dstW / (float) sw, dstH / (float) sh);
        float cropW = dstW / scale, cropH = dstH / scale;
        float left = (sw - cropW) * 0.5f, top = (sh - cropH) * 0.5f;
        Bitmap out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        android.graphics.RectF dst = new android.graphics.RectF(0f, 0f, dstW, dstH);
        android.graphics.Rect srcRect = new android.graphics.Rect(
                Math.max(0, Math.round(left)), Math.max(0, Math.round(top)),
                Math.min(sw, Math.round(left + cropW)), Math.min(sh, Math.round(top + cropH)));
        c.drawBitmap(src, srcRect, dst, p);
        return out;
    }

    @Override protected void onDetachedFromWindow() {
        highlightAnim.cancel();
        mainHandler.removeCallbacks(flushDeferredThumbs);
        deferredThumbs.clear();
        deferredThumbPaths.clear();
        if (thumbExec != null) {
            thumbExec.shutdownNow();
            thumbExec = null;
        }
        thumbLoading.clear();
        thumbFailed.clear();
        thumbCache.evictAll();
        super.onDetachedFromWindow();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.bg);
        listBg.theme(t);
        heading.setColor(t.ink);
        count.setColor(t.ink2);
        highlight.setColor(t.accentSoft);
        empty.setColor(t.ink);
        emptySub.setColor(t.ink2);
        emptyMusicIcon.setTint(t.ink3);
        emptyVideoIcon.setTint(t.ink3);
        rowVideoPlaceholder.setTint(t.ink3);
        resumeBtn.colors(t.accentSoft, t.fillActive, t.accent);
        rebindVisibleRows();
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        c.drawText(video ? "Videos" : "Music", listX + 4, 39, heading);
        String n = items.size() + (video ? " video" : " track") + (items.size() == 1 ? "" : "s");
        count.setTextAlign(Paint.Align.RIGHT);
        float countRight = listX + listW - (resumeBtnVisible ? resumeBtnW + 14 : 4);
        c.drawText(n, countRight, 39, count);
        if (loaded && items.isEmpty()) {
            float cx = listX + listW / 2f;
            float cy = 59 + 235f;
            emptyPaint.setStyle(Paint.Style.FILL);
            emptyPaint.setColor(theme.surface2);
            emptyRect.set(cx - 28f, cy - 28f, cx + 28f, cy + 28f);
            c.drawRoundRect(emptyRect, 16f, 16f, emptyPaint);
            emptyPaint.setStyle(Paint.Style.STROKE);
            emptyPaint.setStrokeWidth(1f);
            emptyPaint.setColor(theme.hairline);
            emptyRect.inset(0.5f, 0.5f);
            c.drawRoundRect(emptyRect, 15.5f, 15.5f, emptyPaint);
            Drawable icon = video ? emptyVideoIcon : emptyMusicIcon;
            icon.setBounds(Math.round(cx - 14f), Math.round(cy - 14f), Math.round(cx + 14f), Math.round(cy + 14f));
            icon.draw(c);
            c.drawText(video ? "No videos found" : "No music found", cx, cy + 56f, empty);
            c.drawText(video
                    ? "Add MP4, MKV, or AVI files to USB or internal storage"
                    : "Add MP3, FLAC, or M4A tracks to USB or internal storage", cx, cy + 79f, emptySub);
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** Rounded sliding selection pill behind the active row, matching RailView's pill feel. */
    private static final class HighlightPill extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        HighlightPill(Context c) {
            super(c);
        }

        void setColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            rect.set(6f, 3f, w - 6f, h - 3f);
            c.drawRoundRect(rect, 14f, 14f, paint);
        }
    }

    // ---------------------------------------------------------------------------------------------

    private final class NowCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final LinearGradient[] artShaders = new LinearGradient[ART.length];
        private final TextPaint title = Ui.text(Ui.BOLD, 21, -.015f), sub = Ui.text(Ui.REGULAR, 15),
                time = Ui.text(Ui.REGULAR, 13.5f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Drawable note;
        private final SliderView seek;
        private final Btn prev, toggle, next;
        private StaticLayout titleLayout;
        private String titleText = "Nothing playing", subText = "Select a track", cur = "0:00", dur = "0:00";
        private boolean lit, playing;
        private int artIndex, shownArt;
        private boolean wasLit;
        private float seekY, btnY, artY = 24, metaY;
        // A track change: the old title and cover go out as the new ones come in (swap runs 0..1)
        private final ValueAnimator swapAnim = ValueAnimator.ofFloat(0f, 1f);
        private StaticLayout oldLayout;
        private String oldSub = "";
        private String rawSub = "Select a track";
        private boolean oldLit;
        private int oldArt, lastIndex = -1, swapDir = 1;
        private float swap = 1f, shiftSeek, shiftBtn;

        NowCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            note = c.getDrawable(R.drawable.ic_note).mutate();
            for (int i = 0; i < ART.length; i++) {
                artShaders[i] = new LinearGradient(104f, artY, 104f + 164f, artY + 164f,
                        ART[i][0], ART[i][1], Shader.TileMode.CLAMP);
            }
            sub.setTextAlign(Paint.Align.CENTER);
            seek = Ui.place(this, new SliderView(c, 8, 13).range(0, 1, 0), 25, 371, 322, SEEK_H);
            seek.setLive(false);
            seek.listener(new SliderView.Listener() {
                @Override public void onStart() { }
                @Override public void onChange(float v) {
                    cur = Ui.duration((long) v);
                    invalidate();
                }
                @Override public void onStop(float v) {
                    if (lit) actions.seek((int) v);
                }
            });
            prev = Ui.place(this, new Btn(c).icon(R.drawable.ic_prev, 32), 60, 470, 68, 68);
            toggle = Ui.place(this, new Btn(c).icon(R.drawable.ic_play, 38), 142, 460, 88, 88);
            next = Ui.place(this, new Btn(c).icon(R.drawable.ic_next, 32), 244, 470, 68, 68);
            prev.setOnClickListener(v -> actions.prev(video));
            toggle.setOnClickListener(v -> actions.toggle(video));
            next.setOnClickListener(v -> actions.next(video));
            prev.setContentDescription("Previous");
            toggle.setContentDescription("Play or pause");
            next.setContentDescription("Next");
            swapAnim.setDuration(520);
            swapAnim.setInterpolator(Ui.OUT);
            swapAnim.addUpdateListener(a -> {
                swap = (float) a.getAnimatedValue();
                float rest = 1f - swap;
                seek.setTranslationY(shiftSeek * rest);
                float btnDy = shiftBtn * rest;
                prev.setTranslationY(btnDy);
                toggle.setTranslationY(btnDy);
                next.setTranslationY(btnDy);
                invalidate(0, 0, getWidth(), 360);
            });
            applyTheme(theme);
            layoutColumn();
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void cancelSwap() {
            swapAnim.cancel();
            if (swap < 1f) {
                swap = 1f;
                seek.setTranslationY(0f);
                prev.setTranslationY(0f);
                toggle.setTranslationY(0f);
                next.setTranslationY(0f);
            }
        }

        @Override protected void onDetachedFromWindow() {
            swapAnim.cancel();
            super.onDetachedFromWindow();
        }

        /** Starts the change from what is on screen now (a change in the middle of one carries on from it). */
        private void startSwap(boolean fromNothing) {
            if (!isShown() || isEnterQuiet() || fromNothing) {
                swapAnim.cancel();
                swap = 1f;
                return;
            }
            swapAnim.cancel();
            swap = 0f;
            swapAnim.start();
        }

        void update(LocalMedia.State s, boolean isVideo) {
            boolean active = s.kind.equals(isVideo ? "video" : "audio") && !s.title.isEmpty();
            lit = active;
            artIndex = active ? Math.max(0, s.index) % ART.length : 0;
            String t = active ? cleanTitle(s.title, "Untitled") : "Nothing playing";
            String artist = s.artist.equals("<unknown>") ? "" : s.artist;
            String sb = active ? (artist.isEmpty() ? "Local Music" : artist) : "Select a track";
            int index = active ? Math.max(0, s.index) : -1;
            boolean changed = !t.equals(titleText) || !sb.equals(rawSub) || (active && index != lastIndex);
            if (changed) {
                if (titleLayout == null) buildTitle();
                oldLayout = titleLayout;
                oldSub = subText;
                oldLit = wasLit;
                oldArt = shownArt;
                swapDir = index >= lastIndex ? 1 : -1;
                float seekWas = seekY, btnWas = btnY;
                titleText = t;
                rawSub = sb;
                subText = Ui.fit(sb, sub, 324);
                titleLayout = null;
                layoutColumn();
                shiftSeek = seekWas - seekY; // the controls glide to where a longer or shorter title puts them
                shiftBtn = btnWas - btnY;
                startSwap(lastIndex < 0 && !active);
            }
            lastIndex = active ? index : lastIndex;
            wasLit = lit;
            shownArt = artIndex;
            boolean nowPlaying = active && s.playing;
            if (nowPlaying != playing) {
                playing = nowPlaying;
                toggle.iconDrawable(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            }
            long d = active ? Math.max(0, s.durationMs) : 0;
            long p = active ? Math.max(0, Math.min(s.positionMs, d > 0 ? d : s.positionMs)) : 0;
            if (seek.syncPlayback(s.path, d, p)) cur = Ui.duration(p);
            dur = Ui.duration(d);
            invalidate(0, (int) seekY + SEEK_H - 8, 372, (int) seekY + SEEK_H + 14);
            invalidate(0, 0, 372, 260);
        }

        private void buildTitle() {
            titleLayout = StaticLayout.Builder.obtain(titleText, 0, titleText.length(), title, 324)
                    .setMaxLines(2).setEllipsize(TextUtils.TruncateAt.END).setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .build();
        }

        /** Art, title, seek bar and buttons share what is left of the height equally. */
        private void layoutColumn() {
            if (titleLayout == null) buildTitle();
            float metaH = titleLayout.getHeight() + 4 + 20, seekH = SEEK_H + 20, btnH = 88;
            float free = 520 - (164 + metaH + seekH + btnH), gap = free / 3f;
            metaY = artY + 164 + gap;
            seekY = metaY + metaH + gap;
            btnY = seekY + seekH + gap;
            Ui.move(seek, 25, Math.round(seekY), 322, SEEK_H);
            Ui.move(prev, 60, Math.round(btnY + 10), 68, 68);
            Ui.move(toggle, 142, Math.round(btnY), 88, 88);
            Ui.move(next, 244, Math.round(btnY + 10), 68, 68);
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            title.setColor(t.ink);
            sub.setColor(t.ink2);
            time.setColor(t.ink2);
            seek.colors(t.accent, t.fill);
            prev.colors(0, t.fill, t.ink);
            next.colors(0, t.fill, t.ink);
            toggle.colors(t.ink, t.ink2, t.surface);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        /** The cover tile: a gradient square once something plays, else a plain tile. */
        private void cover(Canvas c, float ax, boolean on, int art, float alpha) {
            paint.setStyle(Paint.Style.FILL);
            if (on) {
                paint.setColor(Theme.alpha(0x3D007AFF, .24f * alpha));
                r.set(ax - 10f, artY + 5f, ax + 174f, artY + 184f);
                c.drawRoundRect(r, 28f, 28f, paint);
                paint.setColor(Theme.alpha(0x3D007AFF, .36f * alpha));
                r.set(ax - 4f, artY + 8f, ax + 168f, artY + 178f);
                c.drawRoundRect(r, 23f, 23f, paint);
                paint.setShader(artShaders[art]);
                paint.setAlpha(Math.round(255 * alpha));
                r.set(ax, artY, ax + 164, artY + 164);
                c.drawRoundRect(r, 20, 20, paint);
                paint.setShader(null);
            } else {
                paint.setColor(Theme.alpha(theme.surface2, alpha));
                r.set(ax, artY, ax + 164, artY + 164);
                c.drawRoundRect(r, 20, 20, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setColor(Theme.alpha(theme.hairline, alpha));
                r.inset(.5f, .5f);
                c.drawRoundRect(r, 19.5f, 19.5f, paint);
            }
            note.setTint(on ? 0xFFFFFFFF : theme.ink3);
            int nx = (int) ax + 54, ny = (int) artY + 54;
            note.setBounds(nx, ny, nx + 56, ny + 56);
            note.setAlpha(Math.round(255 * alpha));
            note.draw(c);
            note.setAlpha(255);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            float ax = 104;
            // The cover settles in with a small swell while the old one fades into it
            c.save();
            float swell = 1f - .07f * (1f - swap);
            c.scale(swell, swell, ax + 82, artY + 82);
            if (swap < 1f) cover(c, ax, oldLit, oldArt, 1f);
            cover(c, ax, lit, artIndex, swap);
            c.restore();
            if (titleLayout == null) buildTitle();
            // Title and artist: the old ones slip out one way as the new ones arrive from the other
            float slide = 22f * swapDir;
            if (swap < 1f && oldLayout != null) {
                float out = 1f - Ui.clamp(swap * 2.6f, 0f, 1f);
                if (out > 0f) {
                    c.save();
                    c.translate(24 - slide * (1f - out), metaY);
                    int was = title.getAlpha();
                    title.setAlpha(Math.round(was * out));
                    oldLayout.draw(c);
                    title.setAlpha(was);
                    c.restore();
                    int wasSub = sub.getAlpha();
                    sub.setAlpha(Math.round(wasSub * out));
                    c.drawText(oldSub, 186 - slide * (1f - out), metaY + oldLayout.getHeight() + 4 + 15, sub);
                    sub.setAlpha(wasSub);
                }
            }
            float in = swap >= 1f ? 1f : Ui.clamp((swap - .12f) * 1.5f, 0f, 1f);
            float dx = swap >= 1f ? 0f : slide * (1f - swap);
            int was = title.getAlpha(), wasSub = sub.getAlpha();
            title.setAlpha(Math.round(was * in));
            sub.setAlpha(Math.round(wasSub * in));
            c.save();
            c.translate(24 + dx, metaY);
            titleLayout.draw(c);
            c.restore();
            c.drawText(subText, 186 + dx, metaY + titleLayout.getHeight() + 4 + 15, sub);
            title.setAlpha(was);
            sub.setAlpha(wasSub);
            time.setTextAlign(Paint.Align.LEFT);
            c.drawText(cur, 25, seekY + SEEK_H + 3, time);
            time.setTextAlign(Paint.Align.RIGHT);
            c.drawText(dur, 347, seekY + SEEK_H + 3, time);
        }
    }

    private final class TrackRow extends View {
        private final float[] eqH = {.55f, 1f, .72f};
        private static final int THUMB_X = 52, THUMB_Y = 14;
        private final TextPaint num = Ui.text(Ui.MEDIUM, 13.5f), title = Ui.text(Ui.MEDIUM, 17.5f),
                sub = Ui.text(Ui.REGULAR, 13.5f), dur = Ui.text(Ui.REGULAR, 14);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF r = new RectF();
        private final RectF thumbRect = new RectF(THUMB_X, THUMB_Y, THUMB_X + THUMB_W, THUMB_Y + THUMB_H);
        private final RectF thumbBorderRect = new RectF(THUMB_X + 0.5f, THUMB_Y + 0.5f,
                THUMB_X + THUMB_W - 0.5f, THUMB_Y + THUMB_H - 0.5f);
        private final ValueAnimator thumbFade = ValueAnimator.ofFloat(0f, 1f);
        private String itemPath = "", idx = "", titleText = "", subText = "", durText = "";
        private boolean videoMode, active, playing, divider, thumbPending;
        private float resumeFrac, thumbAlpha = 1f;
        private Bitmap thumbBmp;
        private Drawable videoPlaceholder;
        private Theme t = Theme.DAY;
        private int rowH = MUSIC_ROW_H;

        TrackRow(Context c) {
            super(c);
            setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, MUSIC_ROW_H));
            num.setTextAlign(Paint.Align.CENTER);
            dur.setTextAlign(Paint.Align.RIGHT);
            dur.setFontFeatureSettings("tnum");
            thumbFade.setDuration(180L);
            thumbFade.setInterpolator(Ui.OUT);
            thumbFade.addUpdateListener(a -> {
                thumbAlpha = (float) a.getAnimatedValue();
                invalidate(THUMB_X, THUMB_Y, THUMB_X + THUMB_W, THUMB_Y + THUMB_H);
            });
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        @Override protected void onDetachedFromWindow() {
            thumbFade.cancel();
            super.onDetachedFromWindow();
        }

        void onThumbLoaded(String path, Bitmap bmp) {
            if (!videoMode || bmp == null || bmp.isRecycled() || !path.equals(itemPath)) return;
            thumbPending = false;
            applyThumbBitmap(bmp, allowRowAnim());
        }

        void onThumbFailed(String path) {
            if (!videoMode || !path.equals(itemPath)) return;
            thumbPending = false;
            invalidate();
        }

        private void applyThumbBitmap(Bitmap bmp, boolean animate) {
            if (bmp == thumbBmp && bmp != null && !bmp.isRecycled()) return;
            thumbFade.cancel();
            thumbBmp = (bmp != null && !bmp.isRecycled()) ? bmp : null;
            if (thumbBmp != null && animate) {
                thumbAlpha = 0f;
                thumbFade.start();
            } else {
                thumbAlpha = 1f;
            }
            invalidate(THUMB_X, THUMB_Y, THUMB_X + THUMB_W, THUMB_Y + THUMB_H);
        }

        private String formatResolution(int w, int h) {
            int shortSide = Math.min(w, h);
            int longSide = Math.max(w, h);
            if (shortSide <= 0 || longSide <= 0) return "";
            if (shortSide >= 2160 || longSide >= 3840) return "4K";
            if (shortSide >= 1080) return "1080p";
            if (shortSide >= 720) return "720p";
            if (shortSide >= 480) return "480p";
            return w + "\u00d7" + h;
        }

        void bind(int index, LocalMedia.Item item, boolean video, boolean active, boolean playing, boolean hideDivider,
                  int width, Theme theme, Bitmap thumb, boolean thumbPending, Drawable placeholder, float resumeFrac, String statusText) {
            t = theme;
            videoMode = video;
            this.thumbPending = thumbPending;
            videoPlaceholder = placeholder;
            rowH = video ? VIDEO_ROW_H : MUSIC_ROW_H;
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp != null && lp.height != rowH) {
                lp.height = rowH;
                setLayoutParams(lp);
            }
            boolean pathChanged = !item.path.equals(itemPath);
            itemPath = item.path;
            this.active = active;
            this.playing = playing;
            this.resumeFrac = resumeFrac;
            divider = index > 0 && !hideDivider;
            idx = String.valueOf(index + 1);
            durText = Ui.duration(item.durationMs);

            String s = "";
            if (video) {
                String res = formatResolution(item.width, item.height);
                if (!statusText.isEmpty()) s = statusText;
                if (!res.isEmpty()) s = s.isEmpty() ? res : s + " \u00b7 " + res;
                if (!item.folder.isEmpty()) s = s.isEmpty() ? item.folder : s + " \u00b7 " + item.folder;
                if (s.isEmpty()) s = "Video";
            } else {
                if (!item.artist.isEmpty() && !item.artist.equals("<unknown>")) s = item.artist;
                if (!item.album.isEmpty()) s = s.isEmpty() ? item.album : s + " \u00b7 " + item.album;
            }

            int textX = video ? THUMB_X + THUMB_W + 16 : 56;
            title.setTypeface(active ? Ui.BOLD : Ui.MEDIUM);
            float avail = width - textX - 20 - dur.measureText(durText) - 14;
            titleText = Ui.fit(cleanTitle(item.title, "Untitled"), title, Math.max(40f, avail));
            subText = Ui.fit(s, sub, Math.max(40f, avail));
            num.setTypeface(active ? Ui.BOLD : Ui.MEDIUM);
            num.setColor(active ? t.accent : t.ink3);
            title.setColor(active ? t.accent : t.ink);
            sub.setColor(active && !statusText.isEmpty() ? t.accent : t.ink2);
            dur.setColor(t.ink2);
            if (video) {
                if (pathChanged) {
                    applyThumbBitmap(thumb, false);
                } else if (thumb != null && thumbBmp == null) {
                    applyThumbBitmap(thumb, allowRowAnim());
                }
            } else if (thumbBmp != null) {
                applyThumbBitmap(null, false);
            }
            invalidate();
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(MeasureSpec.getSize(wSpec), rowH);
        }

        @Override protected void onDraw(Canvas c) {
            int width = getWidth();
            if (!active && isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.fill);
                r.set(6f, 3f, width - 6f, rowH - 3f);
                c.drawRoundRect(r, 14f, 14f, paint);
            }
            if (divider) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.hairline);
                c.drawRect(videoMode ? THUMB_X + THUMB_W + 16 : 56, 0, width - 20, 1, paint);
            }
            float cy = rowH * 0.5f;
            if (playing) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.accent);
                float eqBase = cy + 7f;
                for (int i = 0; i < 3; i++) {
                    float x = (videoMode ? 21f : 24f) + i * 5f, bar = 14f * eqH[i];
                    r.set(x, eqBase - bar, x + 3f, eqBase);
                    c.drawRoundRect(r, 1.5f, 1.5f, paint);
                }
            } else {
                c.drawText(idx, videoMode ? 28f : 31f, cy + 5f, num);
            }

            if (videoMode) {
                boolean hasBmp = thumbBmp != null && !thumbBmp.isRecycled();
                if (!hasBmp || thumbAlpha < 0.99f) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(t.surface2);
                    c.drawRoundRect(thumbRect, THUMB_R, THUMB_R, paint);
                }
                if (hasBmp) {
                    thumbPaint.setAlpha(Math.round(255 * thumbAlpha));
                    c.drawBitmap(thumbBmp, THUMB_X, THUMB_Y, thumbPaint);
                    thumbPaint.setAlpha(255);
                }
                if (!hasBmp || thumbAlpha < 0.99f) {
                    boolean loading = !hasBmp && thumbPending && allowRowAnim();
                    int cx = THUMB_X + THUMB_W / 2, ty = THUMB_Y + THUMB_H / 2;
                    if (loading) {
                        paint.setStyle(Paint.Style.STROKE);
                        paint.setStrokeWidth(2.2f);
                        paint.setStrokeCap(Paint.Cap.ROUND);
                        paint.setColor(Theme.alpha(t.ink3, 0.35f));
                        r.set(cx - 9f, ty - 9f, cx + 9f, ty + 9f);
                        c.drawOval(r, paint);
                        float sweepAngle = (SystemClock.uptimeMillis() % 900L) * (360f / 900f);
                        paint.setColor(t.accent);
                        c.drawArc(r, sweepAngle, 95f, false, paint);
                        paint.setStrokeCap(Paint.Cap.BUTT);
                        paint.setStyle(Paint.Style.FILL);
                        postInvalidateOnAnimation();
                    } else if (videoPlaceholder != null) {
                        int a = Math.round(255 * (hasBmp ? (1f - thumbAlpha) : 1f));
                        videoPlaceholder.setAlpha(a);
                        videoPlaceholder.setBounds(cx - 12, ty - 12, cx + 12, ty + 12);
                        videoPlaceholder.draw(c);
                        videoPlaceholder.setAlpha(255);
                    }
                }
                if (resumeFrac > 0f) {
                    float barL = THUMB_X + 6f, barR = THUMB_X + THUMB_W - 6f;
                    float barT = THUMB_Y + THUMB_H - 7f, barB = THUMB_Y + THUMB_H - 4f;
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(0x88000000);
                    r.set(barL, barT, barR, barB);
                    c.drawRoundRect(r, 1.5f, 1.5f, paint);
                    paint.setColor(t.accent);
                    r.right = barL + (barR - barL) * resumeFrac;
                    if (r.right - r.left >= 3f) c.drawRoundRect(r, 1.5f, 1.5f, paint);
                }
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(active ? 2f : 1f);
                paint.setColor(active ? t.accent : t.hairline);
                c.drawRoundRect(thumbBorderRect, THUMB_R - 0.5f, THUMB_R - 0.5f, paint);
                paint.setStyle(Paint.Style.FILL);

                int textX = THUMB_X + THUMB_W + 16;
                c.drawText(titleText, textX, 36, title);
                c.drawText(subText, textX, 60, sub);
                c.drawText(durText, width - 20, cy + 5f, dur);
            } else {
                if (subText.isEmpty()) {
                    c.drawText(titleText, 56, 43, title);
                } else {
                    c.drawText(titleText, 56, 32, title);
                    c.drawText(subText, 56, 54, sub);
                }
                c.drawText(durText, width - 18, 42, dur);
            }
        }
    }
}
