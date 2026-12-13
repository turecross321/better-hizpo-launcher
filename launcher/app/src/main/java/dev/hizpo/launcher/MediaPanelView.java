package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ListView;

import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/** The music (now playing card and track list) and video (list only) library. Cinema mode is CinemaView. */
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

    private final Actions actions;
    private final NowCard now;
    private final FrameLayout listCard;
    private final ListView list;
    private final View highlight;
    private final CardDrawable listBg = new CardDrawable(22);
    private final TextPaint heading = Ui.text(Ui.BOLD, 22, -.02f), count = Ui.text(Ui.REGULAR, 13.5f),
            empty = Ui.text(Ui.REGULAR, 14);
    private List<LocalMedia.Item> items = Collections.emptyList();
    private LocalMedia.State state = LocalMedia.State.EMPTY;
    private boolean video, loaded;
    private int activeIndex = -1;
    private boolean activePlaying;
    private Theme theme = Theme.DAY;
    private int listX = 408, listW = 508;

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int i) { return items.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View convert, ViewGroup parent) {
            TrackRow row = convert instanceof TrackRow ? (TrackRow) convert : new TrackRow(parent.getContext());
            boolean active = i == activeIndex;
            row.bind(i, items.get(i), video, active, active && activePlaying, active || i - 1 == activeIndex,
                    parent.getWidth() > 0 ? parent.getWidth() : listW, theme);
            return row;
        }
    };

    MediaPanelView(Context c, Actions a) {
        super(c);
        actions = a;
        setWillNotDraw(false);
        setClipChildren(false);
        now = Ui.place(this, new NowCard(c), 20, 16, 372, 568);
        listCard = new FrameLayout(c) {
            @Override protected void dispatchDraw(Canvas canvas) {
                super.dispatchDraw(canvas);
            }
        };
        listCard.setClipChildren(true);
        listCard.setBackground(listBg);
        listCard.setClipToOutline(true);
        listCard.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), 22);
            }
        });
        highlight = new View(c);
        highlight.setVisibility(GONE);
        highlight.setAlpha(0f);
        listCard.addView(highlight, new FrameLayout.LayoutParams(-1, 74));
        list = new ListView(c);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(0));
        list.setVerticalScrollBarEnabled(false);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        list.setAdapter(adapter);
        list.setOnItemClickListener((p, v, i, id) -> actions.play(video, i));
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int scrollState) { }
            @Override public void onScroll(AbsListView view, int first, int visible, int total) {
                if (activeIndex >= 0 && highlight.getVisibility() == VISIBLE) {
                    highlight.animate().cancel();
                    highlight.setTranslationY(rowTop(activeIndex));
                }
            }
        });
        listCard.addView(list, new FrameLayout.LayoutParams(-1, -1));
        Ui.place(this, listCard, listX, 59, listW, 525);
        applyTheme(theme);
    }

    /** kind: music or video; the list is filled by setItems. */
    void open(boolean video) {
        this.video = video;
        loaded = false;
        items = Collections.emptyList();
        adapter.notifyDataSetChanged();
        now.setVisibility(video ? GONE : VISIBLE);
        listX = video ? 20 : 408;
        listW = video ? 896 : 508;
        Ui.move(listCard, listX, 59, listW, 525);
        applyState();
        invalidate();
    }

    void setItems(boolean forVideo, List<LocalMedia.Item> list) {
        if (forVideo != video) return;
        items = list;
        loaded = true;
        applyState();
        adapter.notifyDataSetChanged();
        invalidate();
    }

    void update(LocalMedia.State s) {
        state = s;
        applyState();
        now.update(s, video);
    }

    private void applyState() {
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
        if (idx != activeIndex || playing != activePlaying) {
            int wasIndex = activeIndex;
            activeIndex = idx;
            activePlaying = playing;
            list.invalidateViews();
            if (idx != wasIndex) moveHighlight(wasIndex, idx);
        }
    }

    private float rowTop(int idx) {
        int first = list.getFirstVisiblePosition();
        View child = list.getChildAt(idx - first);
        if (child != null) return child.getTop();
        View anchor = list.getChildAt(0);
        int base = anchor != null ? anchor.getTop() : 0;
        return base + (idx - first) * 74f;
    }

    private void moveHighlight(int from, int to) {
        highlight.animate().cancel();
        if (to < 0) {
            if (highlight.getVisibility() == VISIBLE) {
                highlight.animate().alpha(0f).setDuration(160).setInterpolator(Ui.IN)
                        .withEndAction(() -> highlight.setVisibility(GONE)).start();
            }
            return;
        }
        list.post(() -> {
            if (activeIndex != to) return;
            float targetY = rowTop(to);
            boolean animate = isShown();
            if (from < 0 || highlight.getVisibility() != VISIBLE || !animate) {
                highlight.setTranslationY(targetY);
                highlight.setVisibility(VISIBLE);
                if (animate) {
                    highlight.setAlpha(0f);
                    highlight.animate().alpha(1f).setDuration(220).setInterpolator(Ui.OUT)
                            .withLayer().withEndAction(null).start();
                } else {
                    highlight.setAlpha(1f);
                }
            } else {
                highlight.animate().translationY(targetY).alpha(1f).setDuration(260)
                        .setInterpolator(Ui.OUT).withLayer().withEndAction(null).start();
            }
        });
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.bg);
        listBg.theme(t);
        heading.setColor(t.ink);
        count.setColor(t.ink2);
        highlight.setBackgroundColor(t.accentSoft);
        empty.setColor(t.ink2);
        empty.setTextAlign(Paint.Align.CENTER);
        list.invalidateViews();
        invalidate();
    }

    @Override protected void onDraw(Canvas c) {
        c.drawText(video ? "Videos" : "Music", listX + 4, 39, heading);
        String n = items.size() + (video ? " video" : " track") + (items.size() == 1 ? "" : "s");
        count.setTextAlign(Paint.Align.RIGHT);
        c.drawText(n, listX + listW - 4, 39, count);
        if (loaded && items.isEmpty()) {
            c.drawText(video ? "No videos found" : "No music found", listX + listW / 2f, 59 + 262 + 5, empty);
        }
    }

    // ---------------------------------------------------------------------------------------------

    private final class NowCard extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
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
        private boolean oldLit;
        private int oldArt, lastIndex = -1, swapDir = 1;
        private float swap = 1f, shiftSeek, shiftBtn;

        NowCard(Context c) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            note = c.getDrawable(R.drawable.ic_note).mutate();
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
                for (View b : new View[]{prev, toggle, next}) b.setTranslationY(shiftBtn * rest);
                invalidate(0, 0, getWidth(), 360);
            });
            applyTheme(theme);
            layoutColumn();
        }

        /** Starts the change from what is on screen now (a change in the middle of one carries on from it). */
        private void startSwap(boolean fromNothing) {
            if (!isShown() || fromNothing) {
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
            boolean changed = !t.equals(titleText) || !sb.equals(subText) || (active && index != lastIndex);
            if (changed) {
                if (titleLayout == null) buildTitle();
                oldLayout = titleLayout;
                oldSub = subText;
                oldLit = wasLit;
                oldArt = shownArt;
                swapDir = index >= lastIndex ? 1 : -1;
                float seekWas = seekY, btnWas = btnY;
                titleText = t;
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
            if (!seek.dragging()) {
                seek.setLive(d > 0);
                seek.setMax(d);
                seek.setValue(p);
                cur = Ui.duration(p);
            }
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
                for (int i = 6; i >= 1; i--) {
                    paint.setColor(Theme.alpha(0x3D007AFF, .12f * (7 - i) / 3f * alpha));
                    r.set(ax - i * 2, artY + 10 - i, ax + 164 + i * 2, artY + 164 + 10 + i * 2);
                    c.drawRoundRect(r, 20 + i * 2, 20 + i * 2, paint);
                }
                paint.setShader(new LinearGradient(ax, artY, ax + 164, artY + 164, ART[art][0], ART[art][1],
                        Shader.TileMode.CLAMP));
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

    private static final class TrackRow extends View {
        private final TextPaint num = Ui.text(Ui.MEDIUM, 13.5f), title = Ui.text(Ui.MEDIUM, 17.5f),
                sub = Ui.text(Ui.REGULAR, 14), dur = Ui.text(Ui.REGULAR, 14);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private String idx = "", titleText = "", subText = "", durText = "";
        private boolean active, playing, divider;
        private Theme t = Theme.DAY;
        private int w;

        TrackRow(Context c) {
            super(c);
            setLayoutParams(new AbsListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 74));
            num.setTextAlign(Paint.Align.CENTER);
            dur.setTextAlign(Paint.Align.RIGHT);
        }

        void bind(int index, LocalMedia.Item item, boolean video, boolean active, boolean playing, boolean hideDivider,
                  int width, Theme theme) {
            t = theme;
            w = width;
            this.active = active;
            this.playing = playing;
            divider = index > 0 && !hideDivider;
            idx = String.valueOf(index + 1);
            durText = Ui.duration(item.durationMs);
            String s = "";
            if (!item.artist.isEmpty() && !item.artist.equals("<unknown>")) s = item.artist;
            if (!item.album.isEmpty() && !video) s = s.isEmpty() ? item.album : s + " · " + item.album;
            title.setTypeface(active ? Ui.BOLD : Ui.MEDIUM);
            float avail = width - 56 - 18 - dur.measureText(durText) - 14;
            titleText = Ui.fit(cleanTitle(item.title, "Untitled"), title, avail);
            subText = Ui.fit(s, sub, avail);
            num.setTypeface(active ? Ui.BOLD : Ui.MEDIUM);
            num.setColor(active ? t.accent : t.ink3);
            title.setColor(active ? t.accent : t.ink);
            sub.setColor(t.ink2);
            dur.setColor(t.ink2);
            invalidate();
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(MeasureSpec.getSize(wSpec), 74);
        }

        @Override protected void onDraw(Canvas c) {
            int width = getWidth();
            if (!active && isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.fill);
                c.drawRect(0, 0, width, 74, paint);
            }
            if (divider) {
                paint.setColor(t.hairline);
                c.drawRect(56, 0, width - 18, 1, paint);
            }
            if (playing) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.accent);
                float[] h = {.55f, 1f, .72f};
                for (int i = 0; i < 3; i++) {
                    float x = 24 + i * 5f, bar = 14 * h[i];
                    r.set(x, 44 - bar, x + 3, 44);
                    c.drawRoundRect(r, 1.5f, 1.5f, paint);
                }
            } else {
                c.drawText(idx, 31, 42, num);
            }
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
