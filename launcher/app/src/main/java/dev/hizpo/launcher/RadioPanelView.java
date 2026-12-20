package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/**
 * FM/AM tuner in two columns (936 x 600). Left: Now Playing card (borderless signal status,
 * favorite star, tuner sheet trigger, dynamic station/frequency hero, contextual SmartPill, and
 * Seek/Play-Pause/Seek transport), plus full-card TunerSheet overlay for band, stepping, dial,
 * scan/RDS learning, and tuner toggles. Right: Stations directory card with full-width
 * All/Favorites filter, scan banner, spacious 76 px hairline-separated rows, and empty-state CTA.
 * Talks to RadioController through Actions.
 */
final class RadioPanelView extends FrameLayout implements Theme.Themed {
    interface Actions {
        void changeBand();
        void ams();
        void setLoc(boolean on);
        void setStereo(boolean on);
        void setRds(boolean on);
        void seek(boolean up);
        void search(boolean up);
        void skipChannel(boolean up, boolean favoritesOnly);
        void tune(int freq, int band, int presetIndex);
        void savePreset(int index);
        void togglePlay();
    }

    // Left column (tuner) and right column (directory), 936 x 600
    private static final int LX = 16, LY = 12, LW = 452, LH = 576, RX = 482, RW = 438;
    private static final int ROW_H = 76, LIST_X = 496, LIST_W = 410, LIST_Y = 94, LIST_BOTTOM = 574;
    private static final int BANNER_X = 500, BANNER_Y = 92, BANNER_W = 402, BANNER_H = 56;
    private static final int PILL_Y = 334, PILL_H = 50, PILL_MIN_W = 204, PILL_MAX_W = 404;

    private static final int FM_MIN = 8750, FM_MAX = 10800, FM_STEP = 10;
    private static final int AM_MIN = 522, AM_MAX = 1620, AM_STEP = 9;
    private static final int DEFAULT_FM = 9800, DEFAULT_AM = 999;

    private static final float[] EQ_BARS = {10f, 18f, 13f};
    private static final float[] EQ_MIN = {5f, 5f, 5f};
    private static final float[] EQ_MAX = {16f, 20f, 18f};
    private static final float[] EQ_SPEED_MS = {0.0068f, 0.0089f, 0.0076f};
    private static final float[] EQ_PHASE = {0f, 1.9f, 3.7f};
    private static final int MIN_NAMED_CHANNELS_FOR_QUIET_LIST = 4;

    private static final int PH_IDLE = 0, PH_AMS = 1, PH_NAMES = 2, PH_DONE = 3;
    private static final long NAME_DWELL_MS = 3800, NAME_EARLY_MS = 450, AMS_START_MS = 8000, AMS_MAX_MS = 90000;
    private static final int TRANSPORT_SEEK_DOWN_X = 88, TRANSPORT_PLAY_X = 196,
            TRANSPORT_SEEK_UP_X = 312;
    private static final long SONG_MEMORY_MS = 5 * 60 * 1000L, SONG_FEEDBACK_MS = 2500L;
    private static final long QUALITY_SETTLE_AFTER_TUNE_MS = 1200L, QUALITY_SETTLE_AFTER_METER_MS = 300L;

    private final Actions actions;
    private final RadioStationStore store;
    private final RadioLogoStore logos;
    private final SavedSongsStore songStore;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Hero hero;
    private final CardView rightCard;
    private final SignalStatusView signalStatus;
    private final EqView heroEq;
    private final StarButton star;
    private final Btn savedBtn, more, seekDown, playPause, seekUp, cancelBtn, emptyCta;
    private final SmartPill smartPill;
    private final WifiHintView wifiHint;
    private final Seg filterSeg;
    private final Banner banner;
    private final FrameLayout listClip;
    private final BounceScrollView scroll;
    private final LinearLayout listBox;
    private final ScanPromptView scanPrompt;
    private final EmptyView empty;
    private final View catcher;
    private TunerSheet tunerSheet;
    private SongHistorySheet savedSongsSheet;
    private Dial dial;
    private int[] dialFreqs;
    private boolean[] dialFavs;
    private final TextPaint rowNameP = Ui.text(Ui.BOLD, 21, -.015f);
    private final TextPaint rowSubP = Ui.text(Ui.MEDIUM, 15f);
    private final TextPaint rowConfirmTitleP = Ui.text(Ui.BOLD, 20f);
    private final TextPaint rowConfirmSubP = Ui.text(Ui.REGULAR, 14.5f);
    private final TextPaint rowBtnP = Ui.text(Ui.BOLD, 15f);
    private final List<Row> rows = new ArrayList<>();
    private final RadioController.SignalMeter signalMeter = new RadioController.SignalMeter();

    private RadioController.State state = RadioController.State.EMPTY;
    private Theme theme = Theme.DAY;
    private boolean playing;
    private boolean viewAm; // which band's stations the page shows: follows the tuner
    private long pinAmUntil;
    private boolean filterFav;
    private int previewFreq; // the dial is being dragged to (or has just been set to) this
    private long lastScrollTouch;

    // Spotted song memory (5 min on same frequency/band) and tap feedback
    private SongSpotter.Song spottedSong;
    private int spottedFreq, spottedBand;
    private long spottedAtMs;
    private String songFeedback;

    // Settled signal quality tracking
    private int lastQualityFreq, pendingQualityFreq, pendingQualityLevel;
    private boolean lastQualityAm, pendingQualityAm, qualityCommitPending;
    private long lastQualityTuneMs;

    // Cached deduplicated FM station list for O(1) SmartPill & Wi-Fi hint evaluation
    private int fmDedupVersion = -1, fmDedupCount;
    private List<RadioStationStore.Station> lastFmStations = Collections.emptyList();
    private boolean scanPromptShown, listNone = true;
    private int lastNamedCount;

    // The list as it was last built, so that it is only built again when something that shows in it has changed
    private int listVersion = -1, listActive = -1;
    private boolean listAm, listFav;
    private long enterQuietUntilMs;
    private RadioController.State pendingUpdate;
    private boolean pendingLogosRefresh;
    private final Runnable flushQuietUpdates = this::runFlushQuietUpdates;
    private Bitmap heroStarFilledBmp, heroStarOutlineBmp, heroStarDimBmp;
    private Bitmap rowStarFilledBmp, rowStarOutlineBmp;
    private Row activeRow;
    private boolean eqAnimScheduled;
    private final Runnable eqAnim = new Runnable() {
        @Override public void run() {
            eqAnimScheduled = false;
            if (!isShown()) return;
            if (heroEq != null) {
                heroEq.setRunning(playing && state.freq > 0);
            }
            if (!playing || activeRow == null) return;
            activeRow.invalidate();
            scheduleEqFrame();
        }
    };

    // Scan and name sweep
    private int phase = PH_IDLE;
    private boolean sawScan, sweepAm, qLearned, qHadName, origValid;
    private int origFreq, origBand, qi, learned;
    private final List<Integer> queue = new ArrayList<>();
    private final Runnable stepTimeout = this::advanceSweep;
    private final Runnable amsWatchdog = this::amsDone;
    private final Runnable doneClear = this::clearDone;
    private final Runnable clearPreview = () -> {
        previewFreq = 0;
        refreshHero();
        maybeScheduleQualityRecord(SystemClock.uptimeMillis());
    };
    private final Runnable storeRefresh = this::onStoreChanged;
    private final Runnable signalTick = this::onSignalTick;
    private final Runnable qualitySettle = this::commitSignalQuality;
    private final Runnable songExpire = () -> {
        clearSpottedSong();
        refreshHero();
    };
    private final Runnable clearSongFeedback = () -> {
        if (songFeedback != null) {
            songFeedback = null;
            refreshHero();
        }
    };
    private final Runnable storeChanged = () -> {
        ui.removeCallbacks(storeRefresh);
        ui.postDelayed(storeRefresh, 60);
    };
    private final Runnable logosChanged = this::onLogosChanged;
    private final Runnable songStoreChanged = this::onSongStoreChanged;

    static boolean isAm(int band, int freq) {
        return RadioStationStore.isAm(band, freq);
    }

    static String formatFreq(int freq, int band) {
        if (freq <= 0) return "--";
        return isAm(band, freq) ? String.valueOf(freq) : String.format(Locale.US, "%.1f", freq / 100f);
    }

    static float dialPercent(int freq, int band) {
        if (freq <= 0) return 50f;
        if (isAm(band, freq)) return Ui.clamp((freq - AM_MIN) / (float) (AM_MAX - AM_MIN) * 100f, 0f, 100f);
        return Ui.clamp((freq - FM_MIN) / (float) (FM_MAX - FM_MIN) * 100f, 0f, 100f);
    }

    RadioPanelView(Context c, Actions a) {
        this(c, RadioStationStore.shared(c), a);
    }

    RadioPanelView(Context c, RadioStationStore stationStore, Actions a) {
        super(c);
        actions = a;
        store = stationStore != null ? stationStore : RadioStationStore.shared(c);
        logos = RadioLogoStore.shared(c);
        songStore = SavedSongsStore.shared(c);
        setClipChildren(false);

        // Left Now Playing card & Right Stations Directory card
        hero = Ui.place(this, new Hero(c), LX, LY, LW, LH);
        rightCard = Ui.place(this, new CardView(c), RX, LY, RW, LH);

        // Left card top bar: borderless signal status, animated EQ, song history, favorite star, tuner options trigger
        signalStatus = Ui.place(this, new SignalStatusView(c), 40, 28, 166, 56);
        heroEq = Ui.place(this, new EqView(c), 212, 49, 18, 14);
        heroEq.setVisibility(GONE);
        savedBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_music, 22).radius(28), 252, 28, 56, 56);
        savedBtn.setContentDescription("Song history");
        star = Ui.place(this, new StarButton(c), 320, 28, 56, 56);
        star.setContentDescription("Favourite");
        star.setOnClickListener(v -> toggleCurrentFavorite());
        more = Ui.place(this, new Btn(c).icon(R.drawable.ic_more, 26), 388, 28, 56, 56);
        more.setContentDescription("Tuner options");

        // Left card contextual SmartPill (mutually exclusive: feedback / favorite song) & Wi-Fi icon hint
        smartPill = Ui.place(this, new SmartPill(c), LX + (LW - PILL_MIN_W) / 2, PILL_Y, PILL_MIN_W, PILL_H);
        smartPill.setVisibility(GONE);
        wifiHint = Ui.place(this, new WifiHintView(c), 40, 542, 404, 30);
        wifiHint.setVisibility(GONE);

        // Left card 3-button transport row (Seek -, Play/Pause, Seek +)
        seekDown = Ui.place(this, new Btn(c).icon(R.drawable.ic_seek_down, 32).radius(38),
                TRANSPORT_SEEK_DOWN_X, 442, 84, 76);
        playPause = Ui.place(this, new Btn(c).icon(R.drawable.ic_play, 38).radius(46),
                TRANSPORT_PLAY_X, 434, 92, 92);
        seekUp = Ui.place(this, new Btn(c).icon(R.drawable.ic_seek_up, 32).radius(38),
                TRANSPORT_SEEK_UP_X, 442, 84, 76);
        seekDown.setContentDescription("Seek down");
        seekUp.setContentDescription("Seek up");
        playPause.setContentDescription("Play or pause");
        playPause.setOnClickListener(v -> actions.togglePlay());
        seekDown.setOnClickListener(v -> {
            userAction();
            actions.skipChannel(false, filterFav);
        });
        seekUp.setOnClickListener(v -> {
            userAction();
            actions.skipChannel(true, filterFav);
        });

        // Right card: full-width All | Favorites segment, scan banner, clipped station list, empty state
        filterSeg = Ui.place(this, new Seg(c, "All", "Favorites"), 500, 28, 402, 52);
        filterSeg.onSelect(i -> {
            filterFav = i == 1;
            refreshList(true);
        });

        banner = Ui.place(this, new Banner(c), BANNER_X, BANNER_Y, BANNER_W, BANNER_H);
        banner.setVisibility(GONE);
        cancelBtn = Ui.place(this, new Btn(c).label("Cancel", Ui.text(Ui.BOLD, 15)).radius(22),
                804, 98, 92, 44);
        cancelBtn.setVisibility(GONE);
        cancelBtn.setOnClickListener(v -> cancelSweep(true));

        listClip = Ui.place(this, new FrameLayout(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        }, LIST_X, LIST_Y, LIST_W, LIST_BOTTOM - LIST_Y);
        listClip.setClipChildren(true);
        listClip.setClipToPadding(true);
        scroll = new BounceScrollView(c);
        scroll.setClipChildren(true);
        scroll.setClipToPadding(true);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOnTouchListener((v, e) -> {
            lastScrollTouch = SystemClock.uptimeMillis();
            return false;
        });
        scroll.setOnScrollChangeListener((v, sx, sy, oldX, oldY) -> updateVisibleRows());
        listClip.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        listBox = new LinearLayout(c) {
            @Override public boolean hasOverlappingRendering() { return false; }
        };
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(0, 0, 0, 24);
        listBox.setClipChildren(true);
        listBox.setClipToPadding(true);
        listBox.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateVisibleRows());
        scroll.addView(listBox, new FrameLayout.LayoutParams(LIST_W, ViewGroup.LayoutParams.WRAP_CONTENT));

        scanPrompt = new ScanPromptView(c);
        FrameLayout.LayoutParams spLp = new FrameLayout.LayoutParams(
                LIST_W - 24, 64, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        spLp.bottomMargin = 12;
        scanPrompt.setVisibility(GONE);
        scanPrompt.setOnClickListener(v -> startScan());
        listClip.addView(scanPrompt, spLp);

        empty = Ui.place(this, new EmptyView(c), LIST_X, LIST_Y, LIST_W, LIST_BOTTOM - LIST_Y);
        empty.setVisibility(GONE);
        emptyCta = Ui.place(this, new Btn(c).label("Scan stations", Ui.text(Ui.BOLD, 18)).radius(30),
                581, 406, 240, 60);
        emptyCta.setVisibility(GONE);
        emptyCta.setOnClickListener(v -> startScan());

        // Full-card TunerSheet / SavedSongsSheet overlays above the Left Card (lazily created on demand)
        rowBtnP.setTextAlign(Paint.Align.CENTER);
        catcher = Ui.place(this, new View(c), 0, 0, 936, 600);
        catcher.setVisibility(GONE);
        catcher.setOnClickListener(v -> closeMenu());
        savedBtn.setOnClickListener(v -> {
            if (savedSongsSheet != null && savedSongsSheet.getVisibility() == VISIBLE) closeMenu();
            else openSavedSongs();
        });
        more.setOnClickListener(v -> {
            if (tunerSheet != null && tunerSheet.getVisibility() == VISIBLE) closeMenu();
            else openTuner();
        });

        applyTheme(theme);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    static final int ROW_CULL_MARGIN_PX = 160;

    /**
     * Marks off-screen station rows {@link View#INVISIBLE} (never {@link View#GONE}) based on scroll
     * position so entering Radio only records DisplayLists for visible rows while preserving exact
     * scroll height (no {@code drawChild} override).
     */
    void updateVisibleRows() {
        if (scroll == null || listBox == null) return;
        int vh = scroll.getHeight();
        if (vh <= 0) vh = LIST_BOTTOM - LIST_Y;
        int sy = scroll.getScrollY();
        int ty = Math.round(listBox.getTranslationY());
        int top = sy - ty - ROW_CULL_MARGIN_PX;
        int bottom = sy - ty + vh + ROW_CULL_MARGIN_PX;
        for (int i = 0, n = listBox.getChildCount(); i < n; i++) {
            View child = listBox.getChildAt(i);
            int ct = child.getTop();
            int cb = child.getBottom();
            if (cb <= ct) continue;
            int vis = (cb > top && ct < bottom) ? VISIBLE : INVISIBLE;
            if (child.getVisibility() != vis) {
                child.setVisibility(vis);
            }
        }
    }

    /** Staggers GPU texture upload for Hero + visible station row logos + star sprites while idle. */
    void prewarmTextures(Handler targetUi, BooleanSupplier alive) {
        prewarmTextures(targetUi, alive, null);
    }

    void prewarmTextures(Handler targetUi, BooleanSupplier alive, BooleanSupplier paused) {
        List<Bitmap> bmps = new ArrayList<>(16);
        if (heroStarFilledBmp != null && !heroStarFilledBmp.isRecycled()) bmps.add(heroStarFilledBmp);
        if (heroStarOutlineBmp != null && !heroStarOutlineBmp.isRecycled()) bmps.add(heroStarOutlineBmp);
        if (heroStarDimBmp != null && !heroStarDimBmp.isRecycled()) bmps.add(heroStarDimBmp);
        if (rowStarFilledBmp != null && !rowStarFilledBmp.isRecycled()) bmps.add(rowStarFilledBmp);
        if (rowStarOutlineBmp != null && !rowStarOutlineBmp.isRecycled()) bmps.add(rowStarOutlineBmp);
        if (hero != null && hero.boundLogoBmp != null && !hero.boundLogoBmp.isRecycled()) {
            bmps.add(hero.boundLogoBmp);
        }
        int limit = Math.min(rows.size(), 10);
        for (int i = 0; i < limit; i++) {
            Bitmap b = rows.get(i).boundBmp;
            if (b != null && !b.isRecycled()) bmps.add(b);
        }
        Ui.prewarmBitmaps(targetUi, bmps, 3, 40L, alive, paused);
    }

    private boolean isEnterQuiet() {
        return SystemClock.uptimeMillis() < enterQuietUntilMs;
    }

    private boolean allowChildAnim() {
        return isShown() && !isEnterQuiet();
    }

    private void scheduleQuietFlush() {
        ui.removeCallbacks(flushQuietUpdates);
        long delay = Math.max(16L, enterQuietUntilMs - SystemClock.uptimeMillis() + 16L);
        ui.postDelayed(flushQuietUpdates, delay);
    }

    private void runFlushQuietUpdates() {
        if (!isAttachedToWindow() || getVisibility() != VISIBLE) {
            pendingUpdate = null;
            pendingLogosRefresh = false;
            return;
        }
        if (isEnterQuiet()) {
            scheduleQuietFlush();
            return;
        }
        RadioController.State next = pendingUpdate;
        pendingUpdate = null;
        boolean refreshLogos = pendingLogosRefresh;
        pendingLogosRefresh = false;
        if (next != null) {
            applyUpdate(next);
        }
        if (refreshLogos) {
            applyLogosChanged();
        }
    }

    private static Bitmap renderStarBitmap(int size, float outerR, boolean filled, float strokeW, int color) {
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setStrokeJoin(Paint.Join.ROUND);
        p.setColor(color);
        if (filled) {
            p.setStyle(Paint.Style.FILL);
        } else {
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(strokeW);
        }
        Path path = new Path();
        starPath(path, size * 0.5f, size * 0.5f, outerR);
        c.drawPath(path, p);
        return Ui.freezeBitmap(bmp);
    }

    private void rebuildStarSprites(Theme t) {
        heroStarFilledBmp = renderStarBitmap(36, 14.5f, true, 0f, t.amber);
        heroStarOutlineBmp = renderStarBitmap(36, 14.5f, false, 2.4f, t.ink2);
        heroStarDimBmp = renderStarBitmap(36, 14.5f, false, 2.4f, t.ink3);
        rowStarFilledBmp = renderStarBitmap(30, 12f, true, 0f, t.amber);
        rowStarOutlineBmp = renderStarBitmap(30, 12f, false, 2.0f, Theme.alpha(t.ink3, 0.55f));
    }

    void setPlaying(boolean on) {
        if (playing == on) return;
        playing = on;
        playPause.iconDrawable(on ? R.drawable.ic_pause : R.drawable.ic_play);
        if (on && spottedSong != null) {
            songStore.recordHeard(spottedSong);
        }
        updateEqAnim();
        if (activeRow != null) activeRow.invalidate();
        refreshHero();
    }

    private void updateEqAnim() {
        ui.removeCallbacks(eqAnim);
        removeCallbacks(eqAnim);
        eqAnimScheduled = false;
        boolean heroWant = playing && state.freq > 0 && isShown();
        boolean rowWant = playing && activeRow != null && isShown();
        long delay = enterQuietUntilMs - SystemClock.uptimeMillis();
        if (heroEq != null) {
            heroEq.setRunning(heroWant && delay <= 16L);
        }
        if (heroWant || rowWant) {
            if (delay > 16L) {
                eqAnimScheduled = true;
                ui.postDelayed(eqAnim, delay);
            } else if (rowWant) {
                scheduleEqFrame();
            }
        }
    }

    private void scheduleEqFrame() {
        if (eqAnimScheduled || !playing || activeRow == null || !isShown()) return;
        eqAnimScheduled = true;
        postOnAnimation(eqAnim);
    }

    private TunerSheet ensureTunerSheet() {
        if (tunerSheet != null) return tunerSheet;
        tunerSheet = Ui.place(this, new TunerSheet(getContext()), LX, LY, LW, LH);
        tunerSheet.setVisibility(GONE);
        dial = tunerSheet.dial;
        tunerSheet.bandSeg.select(viewAm ? 1 : 0);
        tunerSheet.updateBandControls(viewAm);
        dial.setStation(viewAm, state.freq > 0 && isAm(state.band, state.freq) == viewAm ? state.freq : 0);
        if (dialFreqs != null && dialFavs != null) dial.setDots(dialFreqs, dialFavs);
        tunerSheet.set(state, phase == PH_AMS || phase == PH_NAMES);
        updateTunerReadout();
        return tunerSheet;
    }

    private SongHistorySheet ensureSavedSongsSheet() {
        if (savedSongsSheet != null) return savedSongsSheet;
        savedSongsSheet = Ui.place(this, new SongHistorySheet(getContext()), LX, LY, LW, LH);
        savedSongsSheet.setVisibility(GONE);
        return savedSongsSheet;
    }

    private void openTuner() {
        TunerSheet sheet = ensureTunerSheet();
        if (sheet.getVisibility() == VISIBLE) return;
        if (savedSongsSheet != null && savedSongsSheet.getVisibility() == VISIBLE) {
            Ui.sheetOut(savedSongsSheet);
        }
        sheet.set(state, phase == PH_AMS || phase == PH_NAMES);
        updateTunerReadout();
        Ui.fade(catcher, true, Ui.DUR_FAST);
        Ui.sheetIn(sheet);
    }

    private void openSavedSongs() {
        SongHistorySheet sheet = ensureSavedSongsSheet();
        if (sheet.getVisibility() == VISIBLE) return;
        if (tunerSheet != null && tunerSheet.getVisibility() == VISIBLE) {
            Ui.sheetOut(tunerSheet);
        }
        sheet.refresh();
        Ui.fade(catcher, true, Ui.DUR_FAST);
        Ui.sheetIn(sheet);
    }

    void closeMenu() {
        closeMenu(false);
    }

    private void closeMenu(boolean immediate) {
        if (immediate) Ui.hideNow(catcher);
        else Ui.fade(catcher, false, Ui.DUR_FAST);
        if (tunerSheet != null && tunerSheet.getVisibility() == VISIBLE) {
            if (immediate) Ui.hideNow(tunerSheet);
            else Ui.sheetOut(tunerSheet);
        }
        if (savedSongsSheet != null && savedSongsSheet.getVisibility() == VISIBLE) {
            if (immediate) Ui.hideNow(savedSongsSheet);
            else Ui.sheetOut(savedSongsSheet);
        }
    }

    void update(RadioController.State s) {
        if (s == null) return;
        if (isShown() && isEnterQuiet() && state.freq > 0 && phase == PH_IDLE) {
            if (!s.equals(state)) {
                pendingUpdate = s;
                scheduleQuietFlush();
            }
            return;
        }
        pendingUpdate = null;
        applyUpdate(s);
    }

    private void applyUpdate(RadioController.State s) {
        if (s.equals(state)) return;
        state = s;
        boolean am = isAm(s.band, s.freq);
        long now = SystemClock.uptimeMillis();
        if (s.freq != lastQualityFreq || am != lastQualityAm) {
            lastQualityFreq = s.freq;
            lastQualityAm = am;
            lastQualityTuneMs = now;
        }
        if (s.freq > 0 && (now >= pinAmUntil || am == viewAm)) viewAm = am;
        if (previewFreq > 0 && s.freq == previewFreq) {
            previewFreq = 0;
            ui.removeCallbacks(clearPreview);
        }
        if (phase == PH_AMS) {
            if (!am && s.freq > 0 && s.livePs) {
                String valid = RadioStationStore.cleanRdsName(s.ps, s.freq);
                if (!valid.isEmpty()) store.learn(false, s.freq, s.band, valid);
            }
            if (s.scanning) {
                if (!sawScan) {
                    sawScan = true;
                    ui.removeCallbacks(amsWatchdog);
                    ui.postDelayed(amsWatchdog, AMS_MAX_MS);
                }
            } else if (sawScan) {
                amsDone();
            }
        } else if (phase == PH_NAMES && !qLearned && qi < queue.size()) {
            int target = queue.get(qi);
            if (s.freq == target && !isAm(s.band, s.freq) && s.livePs) {
                String valid = RadioStationStore.cleanRdsName(s.ps, s.freq);
                if (!valid.isEmpty()) markStepLearned(valid);
            }
        }
        if (tunerSheet != null) tunerSheet.set(s, phase == PH_AMS || phase == PH_NAMES);
        updateScanBadge();
        updateSpottedSong(s, am);
        refreshAll();
        updateScanPrompt();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        rebuildStarSprites(t);
        setBackgroundColor(t.bg);
        more.colors(t.fill, t.fillActive, t.ink);
        more.badgeColor(t.accent);
        seekDown.colors(t.fill, t.fillActive, t.ink);
        seekUp.colors(t.fill, t.fillActive, t.ink);
        playPause.colors(t.accent, Ui.lerpColor(t.accent, 0xFF000000, .15f), 0xFFFFFFFF);
        cancelBtn.colors(t.surface, t.fillActive, t.ink);
        emptyCta.colors(t.accent, Ui.lerpColor(t.accent, 0xFF000000, .15f), 0xFFFFFFFF);
        hero.applyTheme(t);
        rightCard.applyTheme(t);
        signalStatus.applyTheme(t);
        heroEq.setColor(t.accent);
        star.applyTheme(t);
        smartPill.applyTheme(t);
        wifiHint.applyTheme(t);
        filterSeg.applyTheme(t);
        banner.applyTheme(t);
        scanPrompt.applyTheme(t);
        empty.applyTheme(t);
        for (int i = 0; i < rows.size(); i++) rows.get(i).applyTheme(t);
        savedBtn.colors(0, t.fillActive, t.ink2);
        if (tunerSheet != null) tunerSheet.applyTheme(t);
        if (savedSongsSheet != null) savedSongsSheet.applyTheme(t);
        invalidate();
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        store.addListener(storeChanged);
        logos.addListener(logosChanged);
        songStore.addListener(songStoreChanged);
        refreshAll();
    }

    @Override protected void onDetachedFromWindow() {
        store.removeListener(storeChanged);
        logos.removeListener(logosChanged);
        songStore.removeListener(songStoreChanged);
        cancelSweep(true);
        ui.removeCallbacks(storeRefresh);
        ui.removeCallbacks(flushQuietUpdates);
        pendingUpdate = null;
        pendingLogosRefresh = false;
        ui.removeCallbacks(clearPreview);
        ui.removeCallbacks(signalTick);
        cancelQualityRecord();
        ui.removeCallbacks(songExpire);
        ui.removeCallbacks(clearSongFeedback);
        seekDown.animate().cancel();
        playPause.animate().cancel();
        seekUp.animate().cancel();
        ui.removeCallbacks(eqAnim);
        removeCallbacks(eqAnim);
        eqAnimScheduled = false;
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean isVisible) {
        super.onVisibilityAggregated(isVisible);
        if (isVisible) {
            updateEqAnim();
        } else {
            ui.removeCallbacks(eqAnim);
            removeCallbacks(eqAnim);
            eqAnimScheduled = false;
            if (heroEq != null) heroEq.setRunning(false);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus && isShown()) updateEqAnim();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (ui == null || changed != this) return;
        if (visibility == VISIBLE) {
            // Defer live EQ bar invalidations, async radio Binder echoes & smooth scrolling past the
            // panelIn transition so PowerVR GE8300 never stalls on mid-transition uploads or relayouts.
            enterQuietUntilMs = SystemClock.uptimeMillis() + 340L;
            updateVisibleRows();
            onSignalTick();
            updateEqAnim();
            if (spottedSong != null && (SystemClock.uptimeMillis() - spottedAtMs) >= SONG_MEMORY_MS) {
                clearSpottedSong();
                refreshHero();
            }
            return;
        }
        // The page is left (or a stream of name sweeps would go on tuning behind another screen)
        ui.removeCallbacks(flushQuietUpdates);
        pendingUpdate = null;
        pendingLogosRefresh = false;
        ui.removeCallbacks(eqAnim);
        removeCallbacks(eqAnim);
        eqAnimScheduled = false;
        if (heroEq != null) heroEq.setRunning(false);
        ui.removeCallbacks(signalTick);
        cancelQualityRecord();
        cancelSweep(true);
        closeMenu(true);
    }

    private void onStoreChanged() {
        if (phase == PH_NAMES && !qLearned && !qHadName && qi < queue.size()) {
            String stored = store.nameFor(false, queue.get(qi));
            if (!stored.isEmpty()) markStepLearned(stored);
        }
        refreshAll();
    }

    private void onLogosChanged() {
        if (isShown() && isEnterQuiet()) {
            pendingLogosRefresh = true;
            scheduleQuietFlush();
            return;
        }
        applyLogosChanged();
    }

    private void applyLogosChanged() {
        hero.refreshLogo();
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).refreshLogo();
        }
        updateWifiHint();
        if (getVisibility() != VISIBLE && isAttachedToWindow()) {
            prewarmTextures(ui, () -> isAttachedToWindow() && getVisibility() != VISIBLE);
        }
    }

    private void onSongStoreChanged() {
        refreshHero();
    }

    // ---------------------------------------------------------------------------------------------
    // User actions

    /** Whatever the user touches ends a running sweep, and leaves the tuner where the user sent it. */
    private void userAction() {
        if (phase != PH_IDLE) cancelSweep(false);
    }

    private int bandFor(boolean am) {
        if (state.freq > 0 && isAm(state.band, state.freq) == am) return state.band; // keep FM2, AM3 and so on
        return am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM;
    }

    private void step(boolean up) {
        userAction();
        if (state.freq > 0) {
            int d = isAm(state.band, state.freq) ? AM_STEP : FM_STEP;
            actions.tune(state.freq + (up ? d : -d), state.band, -1);
        } else {
            actions.seek(up);
        }
    }

    private void onBandSeg(int idx) {
        boolean toAm = idx == 1;
        if (toAm == viewAm) return;
        userAction();
        viewAm = toAm;
        pinAmUntil = SystemClock.uptimeMillis() + 2500;
        List<RadioStationStore.Station> list = store.list(toAm, false);
        RadioStationStore.Station best = null;
        for (RadioStationStore.Station s : list) {
            if (best == null || s.lastHeardMs > best.lastHeardMs) best = s;
        }
        int freq = best != null ? best.freq : toAm ? DEFAULT_AM : DEFAULT_FM;
        actions.tune(freq, toAm ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM, -1);
        refreshAll();
    }

    private void toggleCurrentFavorite() {
        int f = previewFreq > 0 ? previewFreq : state.freq;
        if (f <= 0) return;
        boolean am = previewFreq > 0 ? viewAm : isAm(state.band, state.freq);
        if (previewFreq == 0 && state.livePs) {
            store.learn(am, f, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM, state.ps);
        }
        store.toggleChannelFavorite(am, f, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM);
    }

    private void onRowClick(Row row) {
        if (row.confirm) {
            if (row.downX >= row.getWidth() - 126) store.removeChannel(row.am, row.freq);
            else row.setConfirm(false);
            return;
        }
        if (row.downX >= row.getWidth() - 70) {
            store.toggleChannelFavorite(row.am, row.freq, row.am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM);
            return;
        }
        userAction();
        actions.tune(row.freq, bandFor(row.am), -1);
    }

    private void onRowLong(Row row) {
        for (Row other : rows) if (other != row) other.setConfirm(false);
        row.setConfirm(true);
        row.scheduleAutoDismiss();
    }

    // ---------------------------------------------------------------------------------------------
    // Scan and name

    private void captureOrigin() {
        origFreq = state.freq;
        origBand = state.band;
        origValid = state.freq > 0;
    }

    /** Scan: the tuner's own auto-scan, then (FM) a sweep of the stations that still have no name. A second tap stops it. */
    private void startScan() {
        closeMenu();
        if (phase == PH_AMS || phase == PH_NAMES) {
            cancelSweep(true);
            return;
        }
        ui.removeCallbacks(doneClear);
        captureOrigin();
        sweepAm = viewAm;
        phase = PH_AMS;
        sawScan = state.scanning;
        banner.set(sweepAm ? "Scanning stations\u2026" : "Scanning & checking names\u2026", -1f, true);
        showBanner(true, true);
        updateScanBadge();
        updateScanPrompt();
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, true);
        if (!state.scanning) actions.ams();
        ui.postDelayed(amsWatchdog, sawScan ? AMS_MAX_MS : AMS_START_MS);
    }

    /** Learn names: only the sweep, over stored FM stations. */
    private void startNames() {
        closeMenu();
        if (phase == PH_NAMES) {
            cancelSweep(true);
            return;
        }
        if (phase == PH_AMS) return;
        if (viewAm) {
            finish("RDS names are FM only", false, 2200);
            return;
        }
        ui.removeCallbacks(doneClear);
        captureOrigin();
        sweepAm = false;
        beginNames(false);
    }

    private void amsDone() {
        ui.removeCallbacks(amsWatchdog);
        if (phase != PH_AMS) return;
        if (sweepAm) finish("Scan complete", true, 2200);
        else beginNames(true);
    }

    private void beginNames(boolean afterAms) {
        store.mergePresets(state.presets);
        queue.clear();
        List<RadioStationStore.Station> fm = store.list(false, false);
        for (RadioStationStore.Station s : fm) if (!s.named()) queue.add(s.freq);
        if (queue.isEmpty() && !afterAms && !fm.isEmpty()) {
            for (RadioStationStore.Station s : fm) queue.add(s.freq);
        }
        if (queue.isEmpty()) {
            finish(afterAms ? "Scan complete" : "No FM stations yet", afterAms, 2200);
            return;
        }
        phase = PH_NAMES;
        qi = 0;
        learned = 0;
        updateScanBadge();
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, true);
        showBanner(true, true);
        tuneStep();
    }

    private void tuneStep() {
        ui.removeCallbacks(stepTimeout);
        if (qi >= queue.size()) {
            finish(learned == 1 ? "Learned 1 name" : "Learned " + learned + " names", true, 2800);
            return;
        }
        int f = queue.get(qi);
        qLearned = false;
        qHadName = !store.nameFor(false, f).isEmpty();
        banner.set("Checking names " + (qi + 1) + "/" + queue.size() + " \u00b7 "
                + formatFreq(f, RadioStationStore.BAND_FM) + " MHz",
                qi / (float) queue.size(), true);
        actions.tune(f, bandFor(false), -1);
        ui.postDelayed(stepTimeout, NAME_DWELL_MS);
        if (state.freq == f && !isAm(state.band, state.freq) && state.livePs) {
            String valid = RadioStationStore.cleanRdsName(state.ps, state.freq);
            if (!valid.isEmpty()) markStepLearned(valid);
        }
    }

    private void markStepLearned(String name) {
        if (phase != PH_NAMES || qLearned || qi >= queue.size()) return;
        qLearned = true;
        learned++;
        int f = queue.get(qi);
        banner.set("Checking names " + (qi + 1) + "/" + queue.size() + " \u00b7 "
                + (name.isEmpty() ? formatFreq(f, RadioStationStore.BAND_FM) + " MHz" : name),
                (qi + 1) / (float) queue.size(), true);
        ui.removeCallbacks(stepTimeout);
        ui.postDelayed(stepTimeout, NAME_EARLY_MS);
    }

    private void advanceSweep() {
        if (phase == PH_NAMES) {
            qi++;
            tuneStep();
        }
    }

    /** The sweep is over: back to the station the user was on, and the result stays for a moment. */
    private void finish(String message, boolean restore, long ms) {
        ui.removeCallbacks(stepTimeout);
        ui.removeCallbacks(amsWatchdog);
        ui.removeCallbacks(doneClear);
        if (restore && origValid) actions.tune(origFreq, origBand, -1);
        phase = PH_DONE;
        banner.set(message, 1f, false);
        showBanner(true, false);
        updateScanBadge();
        updateScanPrompt();
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, false);
        ui.postDelayed(doneClear, ms);
    }

    private void clearDone() {
        if (phase != PH_DONE) return;
        phase = PH_IDLE;
        showBanner(false, false);
        updateScanPrompt();
        refreshHero();
    }

    private void cancelSweep(boolean restore) {
        ui.removeCallbacks(stepTimeout);
        ui.removeCallbacks(amsWatchdog);
        ui.removeCallbacks(doneClear);
        if (phase == PH_IDLE) return;
        boolean running = phase == PH_AMS || phase == PH_NAMES;
        phase = PH_IDLE;
        if (running && restore && origValid) actions.tune(origFreq, origBand, -1);
        showBanner(false, false);
        updateScanBadge();
        updateScanPrompt();
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, false);
    }

    private void showBanner(boolean on, boolean cancel) {
        Ui.fade(banner, on, Ui.DUR_FAST);
        Ui.fade(cancelBtn, on && cancel, Ui.DUR_FAST);
        int y = on ? BANNER_Y + BANNER_H + 10 : LIST_Y;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) listClip.getLayoutParams();
        int oldY = lp != null ? lp.topMargin : y;
        Ui.move(listClip, LIST_X, y, LIST_W, LIST_BOTTOM - y);
        if (oldY != y && isShown()) {
            float startDy = (oldY - y) + listClip.getTranslationY();
            listClip.animate().cancel();
            listClip.setTranslationY(startDy);
            listClip.animate().translationY(0f).setDuration(240L).setInterpolator(Ui.OUT)
                    .withEndAction(null).start();
        } else {
            listClip.animate().cancel();
            listClip.setTranslationY(0f);
        }
    }

    private void updateScanBadge() {
        more.setBadge(phase == PH_AMS || phase == PH_NAMES || state.scanning);
    }

    // ---------------------------------------------------------------------------------------------
    // Showing the state

    private void refreshAll() {
        updateSignal();
        refreshHero();
        refreshList(false);
    }

    private void updateSignal() {
        signalMeter.update(state, SystemClock.uptimeMillis());
        signalStatus.set(signalMeter.level(), state.freq > 0, signalMeter.isScanning(), viewAm);
        scheduleSignalTick();
    }

    private void onSignalTick() {
        if (signalMeter.tick(SystemClock.uptimeMillis())) {
            signalStatus.set(signalMeter.level(), state.freq > 0, signalMeter.isScanning(), viewAm);
        }
        scheduleSignalTick();
    }

    private void scheduleSignalTick() {
        ui.removeCallbacks(signalTick);
        if (!isAttachedToWindow() || getVisibility() != VISIBLE) {
            cancelQualityRecord();
            return;
        }
        long now = SystemClock.uptimeMillis();
        long delay = signalMeter.nextStepDelayMs(now);
        if (delay > 0) {
            cancelQualityRecord();
            long quietRemaining = Math.max(0L, enterQuietUntilMs - now);
            ui.postDelayed(signalTick, Math.max(delay, quietRemaining));
        } else {
            maybeScheduleQualityRecord(now);
        }
    }

    private void cancelQualityRecord() {
        ui.removeCallbacks(qualitySettle);
        qualityCommitPending = false;
    }

    private void maybeScheduleQualityRecord(long now) {
        if (!isAttachedToWindow() || getVisibility() != VISIBLE
                || state.freq <= 0 || state.scanning || (dial != null && dial.dragging) || previewFreq > 0
                || (phase != PH_IDLE && phase != PH_DONE)
                || signalMeter.level() <= 0 || signalMeter.nextStepDelayMs(now) > 0) {
            cancelQualityRecord();
            return;
        }
        boolean am = isAm(state.band, state.freq);
        int level = signalMeter.level();
        if (qualityCommitPending && pendingQualityAm == am
                && pendingQualityFreq == state.freq && pendingQualityLevel == level) {
            return;
        }
        cancelQualityRecord();
        pendingQualityAm = am;
        pendingQualityFreq = state.freq;
        pendingQualityLevel = level;
        qualityCommitPending = true;
        long remaining = Math.max(QUALITY_SETTLE_AFTER_METER_MS,
                QUALITY_SETTLE_AFTER_TUNE_MS - (now - lastQualityTuneMs));
        ui.postDelayed(qualitySettle, remaining);
    }

    private void commitSignalQuality() {
        qualityCommitPending = false;
        long now = SystemClock.uptimeMillis();
        if (!isAttachedToWindow() || getVisibility() != VISIBLE) return;
        if (state.freq <= 0 || state.scanning || (dial != null && dial.dragging) || previewFreq > 0) return;
        if (phase != PH_IDLE && phase != PH_DONE) return;
        if (signalMeter.nextStepDelayMs(now) > 0) return;
        int quality = signalMeter.level();
        if (quality <= 0) return;
        store.recordQuality(isAm(state.band, state.freq), state.freq, quality);
    }

    private int getFmDedupCount() {
        int v = store.version();
        if (v != fmDedupVersion) {
            fmDedupVersion = v;
            fmDedupCount = RadioStationStore.deduplicateByQuality(store.list(false, false)).size();
        }
        return fmDedupCount;
    }

    private void updateTunerReadout() {
        if (tunerSheet == null) return;
        int f = previewFreq > 0 ? previewFreq : state.freq;
        boolean am = previewFreq > 0 ? viewAm : isAm(state.band, state.freq);
        String name = previewFreq > 0 ? store.nameFor(am, f) : state.ps;
        if (name.isEmpty()) name = store.nameFor(am, f);
        String freqStr = formatFreq(f, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM);
        String unit = am ? "kHz" : "MHz";
        String freqLabel = f > 0 ? (freqStr + " " + unit) : ("-- " + unit);
        String nameLabel = !am && !name.isEmpty()
                ? name
                : (f > 0 ? (am ? "AM Station" : "FM Station") : (am ? "AM Radio" : "FM Radio"));
        tunerSheet.setReadout(freqLabel, nameLabel);
    }

    private void refreshHero() {
        int f = previewFreq > 0 ? previewFreq : state.freq;
        boolean am = previewFreq > 0 ? viewAm : isAm(state.band, state.freq);
        String rawName = previewFreq > 0 ? store.nameFor(am, f) : state.ps;
        if (rawName.isEmpty()) rawName = store.nameFor(am, f);
        boolean named = !am && f > 0 && !rawName.isEmpty();
        String freqStr = formatFreq(f, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM);
        String unit = am ? "kHz" : "MHz";
        String subtitle = f > 0 ? (am ? "AM Station" : "FM Station") : (am ? "AM Radio" : "FM Radio");
        String rt = previewFreq > 0 ? "" : state.rt;
        if (rt.isEmpty() && previewFreq == 0) {
            if (state.scanning) rt = "Searching for stations\u2026";
            else if (f <= 0) rt = state.connected ? "Starting radio\u2026" : "Connecting to tuner\u2026";
            else if (!am && !state.stereo && state.ps.isEmpty()) {
                rt = "Weak signal \u00b7 tap Seek or Scan for nearby stations";
            }
        }
        hero.set(am, f, named, rawName, freqStr, unit, subtitle, rt);
        updateTunerReadout();

        if (previewFreq == 0) {
            if (songFeedback != null) {
                smartPill.setFeedback(songFeedback);
                smartPill.showAnimated();
            } else if (spottedSong != null && phase == PH_IDLE && !state.scanning
                    && state.freq == spottedFreq && state.band == spottedBand) {
                smartPill.setSong(spottedSong, songStore.isFavorite(spottedSong));
                smartPill.showAnimated();
            } else {
                smartPill.hideAnimated();
            }
        } else {
            smartPill.hideAnimated();
        }

        star.set(f > 0 && store.isChannelFavorite(am, f), f > 0);
        signalStatus.set(signalMeter.level(), state.freq > 0, signalMeter.isScanning(), viewAm);
        if (heroEq != null) {
            boolean showEq = state.freq > 0;
            if (!allowChildAnim()) {
                Ui.cancelAnim(heroEq);
                heroEq.setAlpha(1f);
                heroEq.setVisibility(showEq ? VISIBLE : GONE);
            } else if (showEq && heroEq.getVisibility() != VISIBLE) {
                Ui.fade(heroEq, true, Ui.DUR_FAST);
            } else if (!showEq && heroEq.getVisibility() == VISIBLE) {
                Ui.fade(heroEq, false, Ui.DUR_FAST);
            }
            boolean quiet = SystemClock.uptimeMillis() < enterQuietUntilMs - 16L;
            heroEq.setRunning(playing && showEq && isShown() && !quiet);
        }
        updateWifiHint();
        if (tunerSheet != null) {
            tunerSheet.bandSeg.select(viewAm ? 1 : 0);
            tunerSheet.updateBandControls(viewAm);
            dial.setStation(viewAm, state.freq > 0 && isAm(state.band, state.freq) == viewAm ? state.freq : 0);
        }
    }

    private void updateSpottedSong(RadioController.State s, boolean am) {
        long now = SystemClock.uptimeMillis();
        if (s.freq <= 0 || s.scanning || s.freq != spottedFreq || s.band != spottedBand) {
            clearSpottedSong();
        } else if (spottedSong != null && (now - spottedAtMs) >= SONG_MEMORY_MS) {
            clearSpottedSong();
        }
        if (s.freq <= 0 || s.scanning) return;

        String rtInput = (s.rawRt != null && !s.rawRt.isEmpty()) ? s.rawRt : s.rt;
        String stationLabel = !s.ps.isEmpty() ? s.ps : store.nameFor(am, s.freq);
        SongSpotter.Song parsed = SongSpotter.parse(rtInput, stationLabel, s.freq, am, System.currentTimeMillis());
        if (parsed != null) {
            boolean sameSong = spottedSong != null
                    && spottedSong.artist.equals(parsed.artist)
                    && spottedSong.title.equals(parsed.title);
            spottedSong = parsed;
            spottedFreq = s.freq;
            spottedBand = s.band;
            spottedAtMs = now;
            if (playing) {
                songStore.recordHeard(parsed);
            }
            ui.removeCallbacks(songExpire);
            ui.postDelayed(songExpire, SONG_MEMORY_MS);
            if (!sameSong) {
                ui.removeCallbacks(clearSongFeedback);
                songFeedback = null;
            }
        }
    }

    private void clearSpottedSong() {
        spottedSong = null;
        spottedFreq = 0;
        spottedBand = 0;
        spottedAtMs = 0L;
        songFeedback = null;
        ui.removeCallbacks(songExpire);
        ui.removeCallbacks(clearSongFeedback);
    }

    private void onSongPillTap() {
        if (spottedSong == null || songFeedback != null) return;
        boolean nowFav = songStore.toggleFavorite(spottedSong);
        songFeedback = nowFav ? "Added to Favorites" : "Removed from Favorites";
        ui.removeCallbacks(clearSongFeedback);
        ui.postDelayed(clearSongFeedback, SONG_FEEDBACK_MS);
        refreshHero();
    }

    private void updateScanPrompt() {
        boolean show = !listNone && !filterFav && phase == PH_IDLE && !state.scanning
                && lastNamedCount < MIN_NAMED_CHANNELS_FOR_QUIET_LIST;
        scanPrompt.setAm(viewAm);
        int targetPad = show ? 88 : 24;
        if (listBox.getPaddingBottom() != targetPad) {
            listBox.setPadding(0, 0, 0, targetPad);
        }
        if (show == scanPromptShown) return;
        scanPromptShown = show;
        if (!allowChildAnim()) {
            if (show) {
                Ui.cancelAnim(scanPrompt);
                scanPrompt.setAlpha(1f);
                scanPrompt.setScaleX(1f);
                scanPrompt.setScaleY(1f);
                scanPrompt.setTranslationY(0f);
                scanPrompt.setVisibility(VISIBLE);
            } else {
                Ui.hideNow(scanPrompt);
            }
        } else if (show) {
            Ui.popIn(scanPrompt, Ui.DUR_MEDIUM);
        } else {
            Ui.popOut(scanPrompt, Ui.DUR_EXIT);
        }
    }

    private void updateWifiHint() {
        boolean show = !viewAm && logos.needsWifiForIcons(lastFmStations);
        boolean wasShown = wifiHint.getVisibility() == VISIBLE;
        if (show == wasShown) return;
        if (!allowChildAnim()) {
            if (show) {
                Ui.cancelAnim(wifiHint);
                wifiHint.setAlpha(1f);
                wifiHint.setVisibility(VISIBLE);
            } else {
                Ui.hideNow(wifiHint);
            }
        } else {
            Ui.fade(wifiHint, show, show ? Ui.DUR_MEDIUM : Ui.DUR_FAST);
        }
    }

    private void refreshList(boolean force) {
        int v = store.version();
        int active = state.freq > 0 && isAm(state.band, state.freq) == viewAm ? state.freq : 0;
        if (!force && v == listVersion && viewAm == listAm && filterFav == listFav && active == listActive) return;
        boolean filterChanged = filterFav != listFav;
        boolean activeChanged = active != listActive || viewAm != listAm || filterFav != listFav;
        listVersion = v;
        listAm = viewAm;
        listFav = filterFav;
        listActive = active;

        List<RadioStationStore.Station> raw = store.list(viewAm, false);
        List<RadioStationStore.Station> all = viewAm ? raw : RadioStationStore.deduplicateByQuality(raw);
        if (!viewAm) {
            fmDedupVersion = v;
            fmDedupCount = all.size();
            if (all.size() > 1) Collections.sort(all, RadioStationStore.ORDER);
            lastFmStations = all;
        }
        List<RadioStationStore.Station> shown = new ArrayList<>(all.size());
        int[] freqs = new int[all.size()];
        boolean[] favs = new boolean[all.size()];
        int favCount = 0;
        int namedCount = 0;
        for (int i = 0; i < all.size(); i++) {
            RadioStationStore.Station s = all.get(i);
            freqs[i] = s.freq;
            favs[i] = s.favorite;
            if (s.favorite) favCount++;
            if (s.named()) namedCount++;
            if (!filterFav || s.favorite) shown.add(s);
        }
        lastNamedCount = namedCount;
        filterSeg.setLabel(0, all.isEmpty() ? "All" : "All " + all.size());
        filterSeg.setLabel(1, favCount == 0 ? "Favorites" : "Favorites " + favCount);
        dialFreqs = freqs;
        dialFavs = favs;
        if (dial != null) dial.setDots(freqs, favs);

        int activeIndex = -1;
        for (int i = 0; i < shown.size(); i++) {
            RadioStationStore.Station s = shown.get(i);
            boolean on = active > 0 && store.isSameChannel(s.am(), s.freq, active);
            if (on) activeIndex = i;
        }
        Row nextActiveRow = null;
        for (int i = 0; i < shown.size(); i++) {
            RadioStationStore.Station s = shown.get(i);
            boolean on = i == activeIndex;
            boolean showDivider = !on && (i + 1 != activeIndex) && i < shown.size() - 1;
            Row row;
            if (i < rows.size()) {
                row = rows.get(i);
            } else {
                row = new Row(getContext());
                row.setOnClickListener(vw -> onRowClick(row));
                row.setOnLongClickListener(vw -> {
                    onRowLong(row);
                    return true;
                });
                rows.add(row);
                listBox.addView(row, new LinearLayout.LayoutParams(LIST_W, ROW_H));
            }
            row.set(s, on, showDivider);
            if (on) nextActiveRow = row;
        }
        activeRow = nextActiveRow;
        updateEqAnim();
        if (rows.size() > shown.size()) {
            listBox.removeViews(shown.size(), rows.size() - shown.size());
            rows.subList(shown.size(), rows.size()).clear();
        }

        boolean none = shown.isEmpty();
        listNone = none;
        scroll.setVisibility(none ? INVISIBLE : VISIBLE);
        if (filterChanged && !none && isShown()) {
            Ui.glideIn(listBox, 0.35f, filterFav ? 12f : -12f, Ui.DUR_FAST);
        }
        empty.set(filterFav);
        boolean showEmptyCta = none && !filterFav;
        if (!allowChildAnim()) {
            if (none) {
                Ui.cancelAnim(empty);
                empty.setAlpha(1f);
                empty.setVisibility(VISIBLE);
            } else {
                Ui.hideNow(empty);
            }
            if (showEmptyCta) {
                Ui.cancelAnim(emptyCta);
                emptyCta.setAlpha(1f);
                emptyCta.setVisibility(VISIBLE);
            } else {
                Ui.hideNow(emptyCta);
            }
        } else {
            Ui.fade(empty, none, 200L);
            Ui.fade(emptyCta, showEmptyCta, 200L);
        }
        updateScanPrompt();
        updateWifiHint();

        if (activeChanged && activeIndex >= 0 && SystemClock.uptimeMillis() - lastScrollTouch > 4000) {
            final int y = Math.max(0, activeIndex * ROW_H - 2 * ROW_H);
            // Jump directly during panel open (or while hidden) so smoothScrollTo does not dirty
            // the 936x600 hardware layer during panelIn; smooth-scroll only on in-place station changes.
            if (isShown() && SystemClock.uptimeMillis() >= enterQuietUntilMs) {
                scroll.postDelayed(() -> scroll.smoothScrollTo(0, y), 100);
            } else if (listBox.getHeight() > 0) {
                scroll.scrollTo(0, y);
            } else {
                scroll.post(() -> scroll.scrollTo(0, y));
            }
        } else if (activeChanged && activeIndex < 0) {
            scroll.scrollTo(0, 0);
        }
        updateVisibleRows();
    }

    // ---------------------------------------------------------------------------------------------
    // Parts

    private static void starPath(Path p, float cx, float cy, float outer) {
        p.rewind();
        float inner = outer * .45f;
        for (int i = 0; i < 10; i++) {
            double a = -Math.PI / 2 + i * Math.PI / 5;
            float r = (i & 1) == 0 ? outer : inner;
            float x = cx + (float) Math.cos(a) * r, y = cy + (float) Math.sin(a) * r;
            if (i == 0) p.moveTo(x, y);
            else p.lineTo(x, y);
        }
        p.close();
    }

    /** A card with nothing drawn on it. */
    private final class CardView extends View implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);

        CardView(Context c) {
            super(c);
            card.theme(theme);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
        }
    }

    /** The now-playing card: station emblem, dynamic hero typography (named station vs frequency), RadioText, and freq tap zone. */
    private final class Hero extends View implements Theme.Themed {
        private static final float LOGO_X = 190f, LOGO_Y = 84f, LOGO_SIZE = 72f, LOGO_R = 16.5f;

        private final CardDrawable card = new CardDrawable(22);
        private final Paint logoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint logoBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF logoRect = new RectF(LOGO_X, LOGO_Y, LOGO_X + LOGO_SIZE, LOGO_Y + LOGO_SIZE);
        private final RectF logoBorderRect = new RectF(LOGO_X + 0.5f, LOGO_Y + 0.5f,
                LOGO_X + LOGO_SIZE - 0.5f, LOGO_Y + LOGO_SIZE - 0.5f);
        private final Drawable fallbackIcon;

        private final TextPaint nameLarge = Ui.text(Ui.BOLD, 38, -.025f);
        private final TextPaint nameCompact = Ui.text(Ui.BOLD, 32, -.025f);
        private final TextPaint namedFreq = Ui.text(Ui.MEDIUM, 20, -.01f);
        private final TextPaint freqHero = Ui.text(Ui.MEDIUM, 54, -.03f);
        private final TextPaint unitHero = Ui.text(Ui.MEDIUM, 20, -.01f);
        private final TextPaint subHero = Ui.text(Ui.MEDIUM, 17);
        private final TextPaint rtPaint = Ui.text(Ui.REGULAR, 17);

        private boolean hasName, compactName, freqDown, logoAm, logoDirty;
        private int logoFreq;
        private String logoPs = "";
        private Bitmap boundLogoBmp;
        private String psText = "", secFreqText = "", freqText = "--", unitText = "MHz", subText = "FM Radio";
        private String rt1 = "", rt2 = "";
        private float freqW, unitW;

        Hero(Context c) {
            super(c);
            logoBorderPaint.setStyle(Paint.Style.STROKE);
            logoBorderPaint.setStrokeWidth(1f);
            fallbackIcon = c.getDrawable(R.drawable.ic_radio).mutate();
            fallbackIcon.setBounds(210, 104, 242, 136);
            nameLarge.setTextAlign(Paint.Align.CENTER);
            nameCompact.setTextAlign(Paint.Align.CENTER);
            namedFreq.setTextAlign(Paint.Align.CENTER);
            subHero.setTextAlign(Paint.Align.CENTER);
            rtPaint.setTextAlign(Paint.Align.CENTER);
            setSoundEffectsEnabled(false);
            applyTheme(theme);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(boolean am, int freq, boolean named, String rawName, String f, String u, String subtitle, String text) {
            String ps = rawName != null ? rawName : "";
            boolean logoChanged = false;
            if (logoDirty || am != logoAm || freq != logoFreq || !ps.equals(logoPs)) {
                logoDirty = false;
                logoAm = am;
                logoFreq = freq;
                logoPs = ps;
                logoChanged = bindLogo();
            }

            boolean compact = false;
            String n = "";
            String sec = "";
            if (named) {
                compact = nameLarge.measureText(rawName) > 404f;
                n = compact ? Ui.fit(rawName, nameCompact, 404f) : rawName;
                sec = f + " " + u;
            }
            String l1 = "", l2 = "";
            if (text != null && !text.isEmpty()) {
                int n1 = rtPaint.breakText(text, true, 396f, null);
                if (n1 >= text.length()) {
                    l1 = text;
                } else {
                    int cut = text.lastIndexOf(' ', n1);
                    if (cut < n1 / 2) cut = n1;
                    l1 = text.substring(0, cut).trim();
                    l2 = Ui.fit(text.substring(cut).trim(), rtPaint, 396f);
                }
            }
            if (!logoChanged && named == hasName && compact == compactName && n.equals(psText)
                    && sec.equals(secFreqText) && f.equals(freqText) && u.equals(unitText)
                    && subtitle.equals(subText) && l1.equals(rt1) && l2.equals(rt2)) {
                return;
            }
            hasName = named;
            compactName = compact;
            psText = n;
            secFreqText = sec;
            freqText = f;
            unitText = u;
            subText = subtitle;
            rt1 = l1;
            rt2 = l2;
            freqW = freqHero.measureText(freqText);
            unitW = unitHero.measureText(unitText);
            invalidate();
        }

        void refreshLogo() {
            logoDirty = false;
            if (bindLogo()) invalidate();
        }

        private boolean bindLogo() {
            Bitmap next = null;
            if (logoFreq > 0) {
                RadioLogoStore.LogoResult res = logos.resolveOrEnqueue(logoAm, logoFreq, logoPs);
                if (res != null) next = res.bitmap;
            }
            if (next == boundLogoBmp) return false;
            boundLogoBmp = (next != null && !next.isRecycled() && next.getWidth() > 0 && next.getHeight() > 0)
                    ? next : null;
            return true;
        }

        private boolean inFreqTapZone(float x, float y) {
            return x >= 106f && x <= 346f && y >= 196f && y <= 244f;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    freqDown = inFreqTapZone(e.getX(), e.getY());
                    return freqDown;
                case MotionEvent.ACTION_MOVE:
                    if (freqDown && !inFreqTapZone(e.getX(), e.getY())) freqDown = false;
                    return freqDown;
                case MotionEvent.ACTION_UP:
                    if (freqDown && inFreqTapZone(e.getX(), e.getY())) {
                        freqDown = false;
                        openTuner();
                        return true;
                    }
                    freqDown = false;
                    return false;
                case MotionEvent.ACTION_CANCEL:
                    freqDown = false;
                    return false;
                default:
                    return false;
            }
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            fallbackIcon.setTint(t.ink3);
            nameLarge.setColor(t.ink);
            nameCompact.setColor(t.ink);
            namedFreq.setColor(t.ink2);
            freqHero.setColor(t.ink);
            unitHero.setColor(t.ink2);
            subHero.setColor(t.ink2);
            rtPaint.setColor(t.ink2);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
            freqW = freqHero.measureText(freqText);
            unitW = unitHero.measureText(unitText);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            if (boundLogoBmp != null && !boundLogoBmp.isRecycled()) {
                logoPaint.setAlpha(255);
                c.drawBitmap(boundLogoBmp, null, logoRect, logoPaint);
                logoBorderPaint.setColor(theme.hairline);
                c.drawRoundRect(logoBorderRect, LOGO_R - 0.5f, LOGO_R - 0.5f, logoBorderPaint);
            } else {
                logoPaint.setColor(theme.fill);
                c.drawRoundRect(logoRect, LOGO_R, LOGO_R, logoPaint);
                fallbackIcon.draw(c);
            }
            float cx = getWidth() / 2f;
            if (hasName) {
                c.drawText(psText, cx, 204f, compactName ? nameCompact : nameLarge);
                c.drawText(secFreqText, cx, 234f, namedFreq);
            } else {
                float group = freqW + 8f + unitW;
                float x = cx - group / 2f;
                c.drawText(freqText, x, 210f, freqHero);
                c.drawText(unitText, x + freqW + 8f, 210f, unitHero);
                c.drawText(subText, cx, 236f, subHero);
            }
            if (!rt1.isEmpty()) {
                if (rt2.isEmpty()) {
                    c.drawText(rt1, cx, 274f, rtPaint);
                } else {
                    c.drawText(rt1, cx, 268f, rtPaint);
                    c.drawText(rt2, cx, 292f, rtPaint);
                }
            }
        }
    }

    /** Borderless band + live stereo/scan status in the top-left of the Now Playing card (no fake RSSI). */
    private final class SignalStatusView extends View implements Theme.Themed {
        private final TextPaint bandP = Ui.text(Ui.BOLD, 15f);
        private final TextPaint qualP = Ui.text(Ui.MEDIUM, 15f);
        private final float bandDy, qualDy;

        private boolean tuned, scanning, am, stereo;
        private String bandLabel = "FM", statusLabel = "";
        private float bandW;

        SignalStatusView(Context c) {
            super(c);
            Paint.FontMetrics bfm = bandP.getFontMetrics();
            bandDy = -(bfm.ascent + bfm.descent) / 2f;
            Paint.FontMetrics qfm = qualP.getFontMetrics();
            qualDy = -(qfm.ascent + qfm.descent) / 2f;
            set(0, false, false, false);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(int lvl, boolean isTuned, boolean isScanning, boolean isAm) {
            boolean isStereo = !isAm && state != null && state.stereo;
            if (isTuned == tuned && isScanning == scanning && isAm == am && isStereo == stereo) return;
            tuned = isTuned;
            scanning = isScanning;
            am = isAm;
            stereo = isStereo;
            bandLabel = isAm ? "AM" : "FM";
            statusLabel = isScanning ? " \u00b7 Scanning" : (isTuned && isStereo ? " \u00b7 Stereo" : "");
            bandW = bandP.measureText(bandLabel);
            setContentDescription(bandLabel + statusLabel);
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float h = getHeight();
            bandP.setColor(theme.ink2);
            c.drawText(bandLabel, 0f, h / 2f + bandDy, bandP);
            if (!statusLabel.isEmpty()) {
                qualP.setColor(theme.ink3);
                c.drawText(statusLabel, bandW, h / 2f + qualDy, qualP);
            }
        }
    }

    /** Unified contextual SmartPill below RadioText: Feedback / Favorite current song. */
    private final class SmartPill extends View implements Theme.Themed {
        static final int MODE_NONE = 0, MODE_FEEDBACK = 1, MODE_SONG = 2;
        private static final float PAD_L = 16f, PAD_R = 18f, STAR_R = 6.5f, STAR_GAP = 8f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = Ui.text(Ui.BOLD, 16f);
        private final RectF r = new RectF();
        private final Path star = new Path();
        private final float dy;

        private int mode = MODE_NONE;
        private boolean songFavorited;
        private String rawLabel = "";
        private String fittedLabel = "";
        private float textW;

        SmartPill(Context c) {
            super(c);
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
            paint.setStrokeJoin(Paint.Join.ROUND);
            Ui.press(this);
            setClickable(true);
            setOnClickListener(v -> {
                if (mode == MODE_SONG) onSongPillTap();
            });
        }

        private boolean shownTarget;

        void clear() {
            if (mode == MODE_NONE) return;
            mode = MODE_NONE;
            songFavorited = false;
            rawLabel = "";
            fittedLabel = "";
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void showAnimated() {
            if (shownTarget && getVisibility() == VISIBLE) return;
            shownTarget = true;
            if (!allowChildAnim()) {
                Ui.cancelAnim(this);
                setAlpha(1f);
                setScaleX(1f);
                setScaleY(1f);
                setTranslationY(0f);
                setVisibility(VISIBLE);
            } else {
                Ui.popIn(this, 200L);
            }
        }

        void hideAnimated() {
            if (!shownTarget && getVisibility() != VISIBLE) {
                clear();
                return;
            }
            shownTarget = false;
            setClickable(false);
            Ui.cancelAnim(this);
            if (getVisibility() != VISIBLE || !allowChildAnim()) {
                Ui.hideNow(this);
                clear();
                return;
            }
            setPivotX(getWidth() * 0.5f);
            setPivotY(getHeight() * 0.5f);
            animate().alpha(0f).scaleX(0.92f).scaleY(0.92f).translationY(8f)
                    .setDuration(Ui.DUR_FAST).setInterpolator(Ui.IN)
                    .withEndAction(() -> {
                        if (!shownTarget) {
                            setVisibility(GONE);
                            setScaleX(1f);
                            setScaleY(1f);
                            setTranslationY(0f);
                            clear();
                        }
                    }).start();
        }

        void setFeedback(String feedback) {
            applyState(MODE_FEEDBACK, feedback, true);
        }

        void setSong(SongSpotter.Song song, boolean favorited) {
            String prefix = favorited ? "Favorited \u00b7 " : "Favorite \u00b7 ";
            String next;
            if (song.artist.isEmpty()) next = prefix + song.title;
            else if (song.title.isEmpty()) next = prefix + song.artist;
            else next = prefix + song.artist + " \u2013 " + song.title;
            applyState(MODE_SONG, next, favorited);
        }

        private void applyState(int nextMode, String nextLabel, boolean favorited) {
            if (nextMode == mode && songFavorited == favorited && nextLabel.equals(rawLabel)) return;
            mode = nextMode;
            songFavorited = favorited;
            rawLabel = nextLabel;
            setClickable(nextMode != MODE_FEEDBACK);

            float overhead = PAD_L + STAR_R * 2f + STAR_GAP + PAD_R;
            fittedLabel = Ui.fit(rawLabel, tp, PILL_MAX_W - overhead);
            textW = tp.measureText(fittedLabel);
            int targetW = Math.round(Ui.clamp(overhead + textW, PILL_MIN_W, PILL_MAX_W));
            if (getLayoutParams() != null) {
                Ui.move(this, LX + (LW - targetW) / 2, PILL_Y, targetW, PILL_H);
            }
            setContentDescription(rawLabel);
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (mode == MODE_NONE) return;
            float w = getWidth(), h = getHeight();
            float rad = h / 2f;
            boolean warmStyle = mode == MODE_FEEDBACK || songFavorited;

            paint.setStyle(Paint.Style.FILL);
            int bgTint = warmStyle ? Theme.alpha(theme.amber, 0.16f) : theme.accentSoft;
            paint.setColor(Theme.over(bgTint, theme.surface));
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, rad, rad, paint);
            if (isPressed() && mode != MODE_FEEDBACK) {
                paint.setColor(theme.fill);
                c.drawRoundRect(r, rad, rad, paint);
            }

            float strokeW = 1.25f;
            float half = strokeW / 2f;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(strokeW);
            paint.setColor(warmStyle ? Theme.alpha(theme.amber, 0.38f) : Theme.alpha(theme.accent, 0.24f));
            r.set(half, half, w - half, h - half);
            c.drawRoundRect(r, rad - half, rad - half, paint);

            float contentW = STAR_R * 2f + STAR_GAP + textW;
            float startX = (w - contentW) / 2f;
            starPath(star, startX + STAR_R, h / 2f + 0.5f, STAR_R);
            if (warmStyle) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.amber);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.8f);
                paint.setColor(theme.accent);
            }
            c.drawPath(star, paint);

            tp.setColor(warmStyle ? theme.ink : theme.accent);
            c.drawText(fittedLabel, startX + STAR_R * 2f + STAR_GAP, h / 2f + dy, tp);
        }
    }

    /** Smooth animated floating pop-up prompt in the station list when < 4 channels have names. */
    private final class ScanPromptView extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint titleP = Ui.text(Ui.BOLD, 15.5f);
        private final TextPaint subP = Ui.text(Ui.REGULAR, 12.5f);
        private final TextPaint chipP = Ui.text(Ui.BOLD, 13.5f);
        private final Drawable icon;
        private boolean am;
        private String title = "Few channels named", sub = "Tap to scan & learn station names";

        ScanPromptView(Context c) {
            super(c);
            icon = c.getDrawable(R.drawable.ic_radio).mutate();
            chipP.setTextAlign(Paint.Align.CENTER);
            Ui.press(this);
            setClickable(true);
            setContentDescription("Scan for stations");
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void setAm(boolean isAm) {
            if (am == isAm) return;
            am = isAm;
            sub = isAm ? "Tap to search nearby AM stations" : "Tap to scan & learn station names";
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0f || h <= 0f) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.over(theme.accentSoft, theme.surface));
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, 18f, 18f, paint);
            if (isPressed()) {
                paint.setColor(theme.fill);
                c.drawRoundRect(r, 18f, 18f, paint);
            }

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.25f);
            paint.setColor(Theme.alpha(theme.accent, 0.28f));
            r.set(0.6f, 0.6f, w - 0.6f, h - 0.6f);
            c.drawRoundRect(r, 17.4f, 17.4f, paint);

            icon.setTint(theme.accent);
            int iy = Math.round((h - 22f) / 2f);
            icon.setBounds(16, iy, 38, iy + 22);
            icon.draw(c);

            float textMax = Math.max(80f, w - 134f);
            titleP.setColor(theme.ink);
            subP.setColor(theme.ink2);
            c.drawText(Ui.fit(title, titleP, textMax), 48f, 27f, titleP);
            c.drawText(Ui.fit(sub, subP, textMax), 48f, 47f, subP);

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.accent);
            float chipW = 68f, chipH = 34f;
            float cx = w - chipW - 14f, cy = (h - chipH) / 2f;
            r.set(cx, cy, cx + chipW, cy + chipH);
            c.drawRoundRect(r, 17f, 17f, paint);

            chipP.setColor(0xFFFFFFFF);
            Paint.FontMetrics fm = chipP.getFontMetrics();
            c.drawText("Scan", cx + chipW / 2f, h / 2f - (fm.ascent + fm.descent) / 2f, chipP);
        }
    }

    /** Compact hint at the bottom of the Left card when channel icons need Wi-Fi to download. */
    private final class WifiHintView extends View implements Theme.Themed {
        private static final String LABEL = "Connect to Wi-Fi to download channel icons";
        private final TextPaint tp = Ui.text(Ui.MEDIUM, 13f);
        private final Drawable wifiIcon;
        private final float dy;
        private String fitted = LABEL;
        private float textW;

        WifiHintView(Context c) {
            super(c);
            wifiIcon = c.getDrawable(R.drawable.ic_wifi_3).mutate();
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            fitted = Ui.fit(LABEL, tp, Math.max(80f, w - 26f));
            textW = tp.measureText(fitted);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float iconSize = 15f, gap = 7f;
            float totalW = iconSize + gap + textW;
            float startX = Math.max(0f, (w - totalW) / 2f);
            int ix = Math.round(startX);
            int iy = Math.round((h - iconSize) / 2f);
            wifiIcon.setTint(theme.ink3);
            wifiIcon.setBounds(ix, iy, ix + Math.round(iconSize), iy + Math.round(iconSize));
            wifiIcon.draw(c);

            tp.setColor(theme.ink3);
            c.drawText(fitted, startX + iconSize + gap, h / 2f + dy, tp);
        }
    }

    /** CarPlay/iOS-style segmented control with smoothly gliding neutral elevated thumb. */
    private final class Seg extends View implements Theme.Themed {
        private final String[] labels;
        private int sel;
        private float thumbPos;
        private ValueAnimator thumbAnim;
        private final TextPaint tp = Ui.text(Ui.BOLD, 16.5f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float dy;
        private float downX;
        private IntConsumer onSelect;

        Seg(Context c, String... labels) {
            super(c);
            this.labels = labels;
            tp.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
            Ui.press(this);
            setClickable(true);
            setOnClickListener(v -> {
                int n = this.labels.length;
                int picked = Math.max(0, Math.min(n - 1, (int) (downX / (getWidth() / (float) n))));
                select(picked);
                if (onSelect != null) onSelect.accept(picked);
            });
        }

        void onSelect(IntConsumer l) {
            onSelect = l;
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void select(int i) {
            if (sel == i) return;
            sel = i;
            if (thumbAnim != null) thumbAnim.cancel();
            if (!isShown()) {
                thumbPos = i;
                invalidate();
                return;
            }
            thumbAnim = ValueAnimator.ofFloat(thumbPos, (float) i);
            thumbAnim.setDuration(220L);
            thumbAnim.setInterpolator(Ui.OUT);
            thumbAnim.addUpdateListener(a -> {
                thumbPos = (float) a.getAnimatedValue();
                invalidate();
            });
            thumbAnim.start();
        }

        @Override protected void onDetachedFromWindow() {
            if (thumbAnim != null) thumbAnim.cancel();
            super.onDetachedFromWindow();
        }

        void setLabel(int i, String s) {
            if (labels[i].equals(s)) return;
            labels[i] = s;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) downX = e.getX();
            return super.onTouchEvent(e);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.fill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, h / 2f, h / 2f, paint);

            int n = labels.length;
            float seg = (w - 8f) / n;
            float thumbR = (h - 8f) / 2f;
            float l = 4f + thumbPos * seg, rr = l + seg;
            paint.setColor(theme.night ? Theme.over(0x26FFFFFF, theme.surface) : theme.surface);
            r.set(l, 4f, rr, h - 4f);
            c.drawRoundRect(r, thumbR, thumbR, paint);
            if (!theme.night) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1f);
                paint.setColor(theme.hairline);
                r.set(l + 0.5f, 4.5f, rr - 0.5f, h - 4.5f);
                c.drawRoundRect(r, thumbR - 0.5f, thumbR - 0.5f, paint);
            }

            for (int i = 0; i < n; i++) {
                float weight = Ui.clamp(1f - Math.abs(thumbPos - i), 0f, 1f);
                tp.setColor(Ui.lerpColor(theme.ink2, theme.ink, weight));
                c.drawText(labels[i], 4f + (i + .5f) * seg, h / 2f + dy, tp);
            }
        }
    }

    /** The favourite toggle of the station on air: a round button with a star drawn on it. */
    private final class StarButton extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bmpPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private boolean fav, enabled = true;

        StarButton(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(boolean on, boolean can) {
            if (fav == on && enabled == can) return;
            boolean toggled = fav != on;
            fav = on;
            enabled = can;
            if (toggled && allowChildAnim() && getWidth() > 0) {
                animate().cancel();
                setPivotX(getWidth() * 0.5f);
                setPivotY(getHeight() * 0.5f);
                setScaleX(on ? 0.84f : 0.92f);
                setScaleY(on ? 0.84f : 0.92f);
                animate().scaleX(1f).scaleY(1f).setDuration(240L).setInterpolator(Ui.POP)
                        .withEndAction(null).start();
            }
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            if (fav) {
                int bg = Theme.over(Theme.alpha(theme.amber, isPressed() ? .26f : .16f), theme.surface);
                paint.setColor(bg);
            } else {
                paint.setColor(isPressed() ? theme.fillActive : theme.fill);
            }
            c.drawCircle(w / 2f, h / 2f, Math.min(w, h) / 2f, paint);
            Bitmap starBmp = fav ? heroStarFilledBmp : (enabled ? heroStarOutlineBmp : heroStarDimBmp);
            if (starBmp != null && !starBmp.isRecycled()) {
                c.drawBitmap(starBmp, (w - starBmp.getWidth()) * 0.5f, (h - starBmp.getHeight()) * 0.5f + 1f, bmpPaint);
            }
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }
    }

    /** Full-card TunerSheet overlay inside Left Card: band, fine step, interactive dial, scan/RDS, toggles. */
    private final class TunerSheet extends FrameLayout implements Theme.Themed {
        private final CardDrawable card = new CardDrawable(22);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint titleP = Ui.text(Ui.BOLD, 22, -.015f);
        private final TextPaint freqP = Ui.text(Ui.MEDIUM, 34, -.02f);
        private final TextPaint nameP = Ui.text(Ui.MEDIUM, 14f);

        final Seg bandSeg;
        final Btn doneBtn, stepDown, stepUp, scanBtn, namesBtn;
        final Dial dial;
        final ToggleGroup toggles;

        private String freqText = "-- MHz", nameText = "";
        private String lastScanLabel = "Scan & learn", lastNamesLabel = "RDS names";
        private boolean lastAmStep, lastScanActive, lastNamesActive, lastNamesDimmed;

        TunerSheet(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);
            freqP.setTextAlign(Paint.Align.CENTER);
            nameP.setTextAlign(Paint.Align.CENTER);

            bandSeg = Ui.place(this, new Seg(c, "FM", "AM"), 164, 20, 160, 48);
            bandSeg.onSelect(RadioPanelView.this::onBandSeg);

            doneBtn = Ui.place(this, new Btn(c).label("Done", Ui.text(Ui.BOLD, 16)).radius(24),
                    340, 20, 88, 48);
            doneBtn.setOnClickListener(v -> closeMenu());

            stepDown = Ui.place(this, new Btn(c).label("\u22120.1", Ui.text(Ui.BOLD, 17)).radius(30),
                    24, 94, 88, 60);
            stepDown.setContentDescription("Step down");
            stepDown.setOnClickListener(v -> step(false));

            stepUp = Ui.place(this, new Btn(c).label("+0.1", Ui.text(Ui.BOLD, 17)).radius(30),
                    340, 94, 88, 60);
            stepUp.setContentDescription("Step up");
            stepUp.setOnClickListener(v -> step(true));

            dial = Ui.place(this, new Dial(c), 24, 168, 404, 104);

            scanBtn = Ui.place(this, new Btn(c).label("Scan & learn", Ui.text(Ui.BOLD, 17)).radius(18),
                    24, 304, 248, 60);
            scanBtn.setOnClickListener(v -> startScan());

            namesBtn = Ui.place(this, new Btn(c).label("RDS names", Ui.text(Ui.BOLD, 16)).radius(18),
                    284, 304, 144, 60);
            namesBtn.setOnClickListener(v -> startNames());

            toggles = Ui.place(this, new ToggleGroup(c), 24, 380, 404, 168);

            applyTheme(theme);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void setReadout(String f, String n) {
            String fittedName = Ui.fit(n, nameP, 216f);
            if (f.equals(freqText) && fittedName.equals(nameText)) return;
            freqText = f;
            nameText = fittedName;
            invalidate();
        }

        void updateBandControls(boolean am) {
            if (am != lastAmStep) {
                lastAmStep = am;
                stepDown.label(am ? "\u22129" : "\u22120.1");
                stepUp.label(am ? "+9" : "+0.1");
            }
            if (am != lastNamesDimmed) {
                lastNamesDimmed = am;
                namesBtn.setAlpha(am ? 0.45f : 1f);
            }
            updateActionButtons(state, phase == PH_AMS || phase == PH_NAMES);
        }

        void set(RadioController.State s, boolean sweeping) {
            toggles.set(s.loc, s.stereo, s.rds);
            updateActionButtons(s, sweeping);
        }

        private void updateActionButtons(RadioController.State s, boolean sweeping) {
            boolean scanActive = sweeping || s.scanning;
            boolean namesActive = phase == PH_NAMES;
            String nextScanLabel = scanActive ? "Stop scan" : (viewAm ? "Scan AM" : "Scan & learn");
            String nextNamesLabel = namesActive ? "Stop" : "RDS names";
            if (!nextScanLabel.equals(lastScanLabel)) {
                lastScanLabel = nextScanLabel;
                scanBtn.label(nextScanLabel);
            }
            if (!nextNamesLabel.equals(lastNamesLabel)) {
                lastNamesLabel = nextNamesLabel;
                namesBtn.label(nextNamesLabel);
            }
            if (scanActive != lastScanActive) {
                lastScanActive = scanActive;
                applyScanStyle();
            }
            if (namesActive != lastNamesActive) {
                lastNamesActive = namesActive;
                applyNamesStyle();
            }
        }

        private void applyScanStyle() {
            if (lastScanActive) {
                scanBtn.colors(theme.red, Ui.lerpColor(theme.red, 0xFF000000, .15f), 0xFFFFFFFF);
            } else {
                scanBtn.colors(Theme.over(theme.accentSoft, theme.surface), theme.fillActive, theme.accent);
            }
        }

        private void applyNamesStyle() {
            if (lastNamesActive) {
                namesBtn.colors(theme.red, Ui.lerpColor(theme.red, 0xFF000000, .15f), 0xFFFFFFFF);
            } else {
                namesBtn.colors(theme.fill, theme.fillActive, theme.ink);
            }
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            titleP.setColor(t.ink);
            freqP.setColor(t.ink);
            nameP.setColor(t.ink2);
            doneBtn.colors(t.fill, t.fillActive, t.ink);
            stepDown.colors(t.fill, t.fillActive, t.ink);
            stepUp.colors(t.fill, t.fillActive, t.ink);
            applyScanStyle();
            applyNamesStyle();
            bandSeg.applyTheme(t);
            dial.applyTheme(t);
            toggles.applyTheme(t);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("Tuner", 24f, 52f, titleP);
            c.drawText(freqText, 226f, 128f, freqP);
            if (!nameText.isEmpty()) c.drawText(nameText, 226f, 150f, nameP);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.hairline);
            c.drawRect(24f, 288f, 428f, 289f, paint);
        }
    }

    /** Full-card SongHistorySheet overlay inside Left Card: scrollable Song History with Favorites filter. */
    private final class SongHistorySheet extends FrameLayout implements Theme.Themed {
        private static final int ROW_H = 74;
        private final CardDrawable card = new CardDrawable(26);
        private final TextPaint titleP = Ui.text(Ui.BOLD, 22);
        private final TextPaint emptyTitle = Ui.text(Ui.BOLD, 18), emptySub = Ui.text(Ui.REGULAR, 14);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Btn clearBtn, doneBtn;
        private final Seg filterSeg;
        private final BounceScrollView songScroll;
        private final LinearLayout songList;
        private final View emptyBox;
        private boolean filterFavorites;
        private final Runnable storeObserver = this::refresh;

        SongHistorySheet(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);

            clearBtn = Ui.place(this, new Btn(c).label("Clear", Ui.text(Ui.BOLD, 15)).radius(24),
                    240, 20, 88, 48);
            clearBtn.setOnClickListener(v -> songStore.clearUnfavorited());

            doneBtn = Ui.place(this, new Btn(c).label("Done", Ui.text(Ui.BOLD, 16)).radius(24),
                    340, 20, 88, 48);
            doneBtn.setOnClickListener(v -> closeMenu());

            filterSeg = Ui.place(this, new Seg(c, "All", "Favorites"), 24, 86, 404, 46);
            songScroll = Ui.place(this, new BounceScrollView(c), 24, 144, 404, 416);
            songScroll.setVerticalScrollBarEnabled(false);
            songList = new LinearLayout(c);
            songList.setOrientation(LinearLayout.VERTICAL);
            songScroll.addView(songList, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            filterSeg.onSelect(i -> {
                boolean nextFav = i == 1;
                if (filterFavorites == nextFav) return;
                filterFavorites = nextFav;
                refresh();
                if (isShown() && songList.getChildCount() > 0) {
                    Ui.glideIn(songList, 0.35f, nextFav ? 12f : -12f, Ui.DUR_FAST);
                }
            });

            emptyTitle.setTextAlign(Paint.Align.CENTER);
            emptySub.setTextAlign(Paint.Align.CENTER);
            emptyBox = Ui.place(this, new View(c) {
                @Override protected void onDraw(Canvas canvas) {
                    float cx = getWidth() * 0.5f;
                    canvas.drawText(filterFavorites ? "No favorites yet" : "No songs heard yet", cx, 154f, emptyTitle);
                    canvas.drawText(filterFavorites
                            ? "Star a song in history or on air."
                            : "Songs spotted on RDS radio appear here.", cx, 184f, emptySub);
                }
            }, 24, 144, 404, 416);

            applyTheme(theme);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            songStore.addListener(storeObserver);
            refresh();
        }

        @Override protected void onDetachedFromWindow() {
            songStore.removeListener(storeObserver);
            super.onDetachedFromWindow();
        }

        void refresh() {
            int total = songStore.size();
            int favs = songStore.favoriteCount();
            int unfavorited = songStore.unfavoritedCount();
            filterSeg.setLabel(0, total == 0 ? "All" : "All " + total);
            filterSeg.setLabel(1, favs == 0 ? "Favorites" : "Favorites " + favs);

            List<SongSpotter.Song> items = songStore.list(filterFavorites);
            boolean hasItems = !items.isEmpty();
            boolean showClear = !filterFavorites && unfavorited > 0;
            if (isShown()) {
                Ui.fade(clearBtn, showClear, Ui.DUR_FAST);
                Ui.fade(emptyBox, !hasItems, 200L);
            } else {
                clearBtn.setVisibility(showClear ? VISIBLE : GONE);
                emptyBox.setVisibility(hasItems ? GONE : VISIBLE);
            }
            emptyBox.invalidate();
            songScroll.setVisibility(hasItems ? VISIBLE : INVISIBLE);
            songList.removeAllViews();
            Context c = getContext();
            for (int i = 0; i < items.size(); i++) {
                SongSpotter.Song song = items.get(i);
                boolean nextIsFav = i + 1 < items.size() && items.get(i + 1).favorite;
                boolean showDivider = !song.favorite && !nextIsFav && i < items.size() - 1;
                songList.addView(new SongHistoryRow(c, song, showDivider),
                        new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, ROW_H));
            }
        }

        @Override public void applyTheme(Theme t) {
            card.theme(t);
            titleP.setColor(t.ink);
            emptyTitle.setColor(t.ink);
            emptySub.setColor(t.ink2);
            clearBtn.colors(t.fill, t.fillActive, t.red);
            doneBtn.colors(t.fill, t.fillActive, t.ink);
            filterSeg.applyTheme(t);
            for (int i = 0; i < songList.getChildCount(); i++) {
                View child = songList.getChildAt(i);
                if (child instanceof Theme.Themed) ((Theme.Themed) child).applyTheme(t);
            }
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);
            c.drawText("Song history", 24f, 52f, titleP);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.hairline);
            c.drawRect(24f, 76f, 428f, 77f, paint);
        }

        private final class SongHistoryRow extends FrameLayout implements Theme.Themed {
            private final SongSpotter.Song song;
            private final boolean showHairline;
            private final TextPaint mainP = Ui.text(Ui.BOLD, 16);
            private final TextPaint subP = Ui.text(Ui.REGULAR, 13.5f);
            private final Paint rowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final RectF rowRect = new RectF();
            private final Path starPath = new Path();
            private final Btn delBtn;
            private String mainText = "", subText = "";
            private boolean fav;
            private float favT;
            private ValueAnimator favAnim;

            SongHistoryRow(Context c, SongSpotter.Song song, boolean showHairline) {
                super(c);
                this.song = song;
                this.fav = song.favorite;
                this.favT = song.favorite ? 1f : 0f;
                this.showHairline = showHairline;
                setWillNotDraw(false);
                setClickable(true);
                Ui.press(this);
                setOnClickListener(v -> {
                    boolean next = songStore.toggleFavorite(song);
                    animateFav(next);
                });
                delBtn = Ui.place(this, new Btn(c).label("\u00d7", Ui.text(Ui.BOLD, 18)).radius(17),
                        364, 20, 34, 34);
                delBtn.setContentDescription("Remove song");
                delBtn.setOnClickListener(v -> songStore.remove(song));
                applyTheme(theme);
            }

            private void animateFav(boolean next) {
                if (fav == next) return;
                fav = next;
                if (favAnim != null) favAnim.cancel();
                if (!isShown()) {
                    favT = next ? 1f : 0f;
                    invalidate();
                    return;
                }
                favAnim = ValueAnimator.ofFloat(favT, next ? 1f : 0f).setDuration(200L);
                favAnim.setInterpolator(Ui.OUT);
                favAnim.addUpdateListener(a -> {
                    favT = (float) a.getAnimatedValue();
                    invalidate();
                });
                favAnim.start();
            }

            @Override protected void onDetachedFromWindow() {
                if (favAnim != null) favAnim.cancel();
                super.onDetachedFromWindow();
            }

            @Override public void applyTheme(Theme t) {
                mainP.setColor(t.ink);
                subP.setColor(t.ink2);
                delBtn.colors(t.fill, t.fillActive, t.ink2);
                invalidate();
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                float avail = Math.max(80f, w - 102f);
                String primary = !song.title.isEmpty() ? song.title : song.artist;
                String stationInfo = song.stationLabel();
                String secondary;
                if (!song.artist.isEmpty() && !song.title.isEmpty()) {
                    secondary = stationInfo.isEmpty() ? song.artist : (song.artist + " \u00b7 " + stationInfo);
                } else {
                    secondary = stationInfo;
                }
                mainText = Ui.fit(primary, mainP, avail);
                subText = Ui.fit(secondary, subP, avail);
                starPath(starPath, w - 64f, h / 2f, 11f);
            }

            @Override protected void onDraw(Canvas c) {
                int w = getWidth(), h = getHeight();
                if (favT > 0.01f) {
                    rowRect.set(0f, 4f, w, h - 4f);
                    rowPaint.setStyle(Paint.Style.FILL);
                    int favBg = Theme.over(Theme.alpha(theme.amber, 0.13f), theme.surface);
                    rowPaint.setColor(Theme.alpha(favBg, favT));
                    c.drawRoundRect(rowRect, 14f, 14f, rowPaint);

                    rowPaint.setStyle(Paint.Style.STROKE);
                    rowPaint.setStrokeWidth(1f);
                    rowPaint.setColor(Theme.alpha(theme.amber, 0.28f * favT));
                    c.drawRoundRect(rowRect, 14f, 14f, rowPaint);
                } else if (showHairline) {
                    rowPaint.setStyle(Paint.Style.FILL);
                    rowPaint.setColor(theme.hairline);
                    c.drawRect(8f, h - 1f, w - 8f, h, rowPaint);
                }

                c.drawText(mainText, 12f, 32f, mainP);
                if (!subText.isEmpty()) c.drawText(subText, 12f, 54f, subP);

                if (favT > 0.01f) {
                    rowPaint.setStyle(Paint.Style.FILL);
                    rowPaint.setColor(Theme.alpha(theme.amber, favT));
                    c.drawPath(starPath, rowPaint);
                }
                if (favT < 0.99f) {
                    rowPaint.setStyle(Paint.Style.STROKE);
                    rowPaint.setStrokeWidth(2f);
                    rowPaint.setStrokeJoin(Paint.Join.ROUND);
                    rowPaint.setColor(Theme.alpha(theme.ink3, 0.55f * (1f - favT)));
                    c.drawPath(starPath, rowPaint);
                }
            }
        }
    }

    /** 3-row grouped tuner settings with pill toggle switches inside TunerSheet (404 x 168). */
    private final class ToggleGroup extends View implements Theme.Themed {
        private static final int ROW_COUNT = 3;
        private static final float ROW_H_TOGGLE = 56f;
        private final String[] labels = {"Local stations only (LOC)", "Stereo reception", "RDS info & names"};
        private final boolean[] values = new boolean[ROW_COUNT];
        private final float[] knobPos = new float[ROW_COUNT];
        private final ValueAnimator[] knobAnims = new ValueAnimator[ROW_COUNT];
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = Ui.text(Ui.MEDIUM, 17f);
        private final RectF r = new RectF();
        private final float dy;
        private int pressedRow = -1;

        ToggleGroup(Context c) {
            super(c);
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
            setClickable(true);
            setSoundEffectsEnabled(false);
            setHapticFeedbackEnabled(false);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(boolean loc, boolean stereo, boolean rds) {
            if (values[0] == loc && values[1] == stereo && values[2] == rds) return;
            setRow(0, loc);
            setRow(1, stereo);
            setRow(2, rds);
            invalidate();
        }

        private void setRow(int idx, boolean on) {
            if (values[idx] == on) return;
            values[idx] = on;
            float target = on ? 1f : 0f;
            if (knobAnims[idx] != null) knobAnims[idx].cancel();
            if (!isShown()) {
                knobPos[idx] = target;
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(knobPos[idx], target);
            a.setDuration(200L);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(anim -> {
                knobPos[idx] = (float) anim.getAnimatedValue();
                invalidate();
            });
            knobAnims[idx] = a;
            a.start();
        }

        @Override protected void onDetachedFromWindow() {
            for (int i = 0; i < ROW_COUNT; i++) {
                if (knobAnims[i] != null) knobAnims[i].cancel();
            }
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.surface2);
            r.set(0f, 0f, w, h);
            c.drawRoundRect(r, 18f, 18f, paint);

            for (int i = 0; i < ROW_COUNT; i++) {
                float top = i * ROW_H_TOGGLE;
                float cy = top + ROW_H_TOGGLE / 2f;
                if (i == pressedRow) {
                    paint.setColor(theme.fill);
                    r.set(4f, top + 3f, w - 4f, top + ROW_H_TOGGLE - 3f);
                    c.drawRoundRect(r, 14f, 14f, paint);
                }
                if (i > 0 && i != pressedRow && i - 1 != pressedRow) {
                    paint.setColor(theme.hairline);
                    c.drawRect(18f, top, 386f, top + 1f, paint);
                }
                tp.setColor(theme.ink);
                c.drawText(labels[i], 18f, cy + dy, tp);

                float pos = knobPos[i];
                paint.setColor(Ui.lerpColor(theme.fillActive, theme.accent, pos));
                r.set(336f, cy - 14f, 386f, cy + 14f);
                c.drawRoundRect(r, 14f, 14f, paint);

                paint.setColor(0xFFFFFFFF);
                c.drawCircle(350f + 22f * pos, cy, 11f, paint);
            }
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int row = (int) (e.getY() / ROW_H_TOGGLE);
            if (e.getX() < 0 || e.getX() >= getWidth() || e.getY() < 0 || row < 0 || row >= ROW_COUNT) row = -1;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_MOVE:
                    if (row != pressedRow) {
                        pressedRow = row;
                        invalidate();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (pressedRow >= 0 && pressedRow == row) {
                        if (row == 0) actions.setLoc(!state.loc);
                        else if (row == 1) actions.setStereo(!state.stereo);
                        else actions.setRds(!state.rds);
                    }
                    pressedRow = -1;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    pressedRow = -1;
                    invalidate();
                    return true;
                default:
                    return true;
            }
        }
    }

    /** The dial inside TunerSheet: ticks, a dot for every known station, and a draggable needle. */
    private final class Dial extends View implements Theme.Themed {
        private static final float X0 = 16f, X1 = 388f, SNAP = 11f;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint lbl = Ui.text(Ui.MEDIUM, 13f);
        private boolean am;
        private int freq;
        private int[] dots = new int[0];
        private boolean[] favs = new boolean[0];
        private float needle = Float.NaN, needleTarget = Float.NaN;
        private ValueAnimator anim;
        private boolean dragging;

        Dial(Context c) {
            super(c);
            lbl.setTextAlign(Paint.Align.CENTER);
            setClickable(true);
            setSoundEffectsEnabled(false);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void setStation(boolean isAm, int f) {
            boolean bandChanged = am != isAm;
            am = isAm;
            freq = f;
            if (dragging || previewFreq > 0) return; // the finger (or the tune it asked for) decides
            moveNeedleTo(f > 0 ? xFor(f) : (X0 + X1) / 2f, bandChanged);
        }

        void setDots(int[] f, boolean[] fav) {
            dots = f;
            favs = fav;
            invalidate();
        }

        private float xFor(int f) {
            float p = am ? (f - AM_MIN) / (float) (AM_MAX - AM_MIN) : (f - FM_MIN) / (float) (FM_MAX - FM_MIN);
            return X0 + Ui.clamp(p, 0f, 1f) * (X1 - X0);
        }

        private int freqAt(float x) {
            float p = Ui.clamp((x - X0) / (X1 - X0), 0f, 1f);
            int f;
            if (am) f = AM_MIN + Math.round(p * (AM_MAX - AM_MIN) / (float) AM_STEP) * AM_STEP;
            else f = FM_MIN + Math.round(p * (FM_MAX - FM_MIN) / (float) FM_STEP) * FM_STEP;
            float bd = SNAP;
            for (int d : dots) {
                float dd = Math.abs(xFor(d) - x);
                if (dd < bd) {
                    bd = dd;
                    f = d;
                }
            }
            return f;
        }

        private void moveNeedleTo(float x, boolean jump) {
            if (x == needleTarget) return;
            needleTarget = x;
            if (anim != null) anim.cancel();
            if (jump || Float.isNaN(needle) || !isShown()) {
                needle = x;
                invalidate();
                return;
            }
            anim = ValueAnimator.ofFloat(needle, x).setDuration(250);
            anim.setInterpolator(Ui.OUT);
            anim.addUpdateListener(a -> {
                needle = (float) a.getAnimatedValue();
                invalidate();
            });
            anim.start();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) anim.cancel();
            super.onDetachedFromWindow();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    dragging = true;
                    cancelQualityRecord();
                    // fall through
                case MotionEvent.ACTION_MOVE: {
                    if (!dragging) return true;
                    if (anim != null) anim.cancel();
                    float x = Ui.clamp(e.getX(), X0, X1);
                    int f = freqAt(x);
                    needle = needleTarget = xFor(f);
                    if (f != previewFreq) {
                        previewFreq = f;
                        refreshHero();
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (!dragging) return true;
                    dragging = false;
                    int f = freqAt(Ui.clamp(e.getX(), X0, X1));
                    needle = needleTarget = xFor(f);
                    previewFreq = f;
                    cancelQualityRecord();
                    ui.removeCallbacks(clearPreview);
                    ui.postDelayed(clearPreview, 1500);
                    refreshHero();
                    userAction();
                    actions.tune(f, bandFor(viewAm), -1);
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    if (!dragging) return true;
                    dragging = false;
                    previewFreq = 0;
                    refreshHero();
                    needleTarget = Float.NaN;
                    moveNeedleTo(freq > 0 ? xFor(freq) : (X0 + X1) / 2f, false);
                    maybeScheduleQualityRecord(SystemClock.uptimeMillis());
                    return true;
                default:
                    return true;
            }
        }

        @Override protected void onDraw(Canvas c) {
            paint.setStyle(Paint.Style.FILL);
            // 41 ticks, every fifth taller
            for (int i = 0; i <= 40; i++) {
                boolean major = i % 5 == 0;
                paint.setColor(theme.ink3);
                paint.setAlpha(major ? 115 : 56);
                float x = X0 + (X1 - X0) * i / 40f;
                c.drawRect(x - .5f, 80f - (major ? 20f : 10f), x + .5f, 80f, paint);
            }
            // The known stations
            for (int i = 0; i < dots.length; i++) {
                float x = xFor(dots[i]);
                if (favs[i]) {
                    paint.setColor(theme.amber);
                    c.drawCircle(x, 40f, 4.5f, paint);
                } else {
                    paint.setColor(theme.ink3);
                    paint.setAlpha(190);
                    c.drawCircle(x, 40f, 3.5f, paint);
                }
            }
            // The needle
            if (!Float.isNaN(needle)) {
                paint.setColor(theme.accent);
                r.set(needle - 1.5f, 20f, needle + 1.5f, 88f);
                c.drawRoundRect(r, 1.5f, 1.5f, paint);
                c.drawCircle(needle, 18f, dragging ? 9f : 7f, paint);
                paint.setColor(0xFFFFFFFF);
                c.drawCircle(needle, 18f, 2.6f, paint);
            }
            lbl.setColor(theme.ink3);
            c.drawText(am ? String.valueOf(AM_MIN) : "87.5", X0, 100f, lbl);
            c.drawText(am ? String.valueOf(AM_MAX) : "108.0", X1, 100f, lbl);
        }
    }

    /** "Scanning names (3/12)..." with a progress bar. A negative progress is a bar that just moves. */
    private final class Banner extends View implements Theme.Themed {
        private final TextPaint tp = Ui.text(Ui.BOLD, 16);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private String text = "", fittedText = "";
        private float progress;
        private boolean cancelShown;

        Banner(Context c) {
            super(c);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(String t, float p, boolean cancel) {
            text = t == null ? "" : t;
            progress = p;
            cancelShown = cancel;
            updateFittedText(getWidth());
            invalidate();
        }

        private void updateFittedText(int w) {
            int width = w > 0 ? w : BANNER_W;
            float right = cancelShown ? width - 110f : width - 16f;
            fittedText = Ui.fit(text, tp, Math.max(40f, right - 16f));
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            updateFittedText(w);
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.over(theme.accentSoft, theme.surface));
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 16, 16, paint);
            tp.setColor(theme.accent);
            float right = cancelShown ? w - 110f : w - 16f;
            c.drawText(fittedText, 16, 25, tp);
            paint.setColor(Theme.alpha(theme.accent, .2f));
            r.set(16, 36, right, 42);
            c.drawRoundRect(r, 3, 3, paint);
            paint.setColor(theme.accent);
            float bw = right - 16;
            if (progress < 0) {
                float ph = (SystemClock.uptimeMillis() % 1400) / 1400f;
                float seg = bw * .3f, x0 = 16 + (bw - seg) * (ph < .5f ? ph * 2 : 2 - ph * 2);
                r.set(x0, 36, x0 + seg, 42);
                postInvalidateOnAnimation();
            } else {
                r.set(16, 36, 16 + Math.max(6, bw * Ui.clamp(progress, 0f, 1f)), 42);
            }
            c.drawRoundRect(r, 3, 3, paint);
        }
    }

    /** No stations, or no favourites, yet. */
    private final class EmptyView extends View implements Theme.Themed {
        private final TextPaint title = Ui.text(Ui.BOLD, 22), sub = Ui.text(Ui.REGULAR, 16);
        private final Drawable icon;
        private boolean favorites;

        EmptyView(Context c) {
            super(c);
            icon = c.getDrawable(R.drawable.ic_radio).mutate();
            title.setTextAlign(Paint.Align.CENTER);
            sub.setTextAlign(Paint.Align.CENTER);
            applyTheme(theme);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(boolean fav) {
            if (favorites == fav) return;
            favorites = fav;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            icon.setTint(t.ink3);
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f;
            icon.setBounds((int) cx - 28, 112, (int) cx + 28, 168);
            icon.draw(c);
            title.setColor(theme.ink);
            sub.setColor(theme.ink2);
            c.drawText(favorites ? "No favorites yet" : "No stations yet", cx, 212, title);
            if (favorites) {
                c.drawText("Tap the star next to a station", cx, 244, sub);
                c.drawText("to keep it at the top.", cx, 268, sub);
            } else {
                c.drawText("Scan the band to find stations", cx, 244, sub);
                c.drawText("and learn their names.", cx, 268, sub);
            }
        }
    }

    /** One station of the directory: spacious 76 px row with station logo, quiet hairlines, soft active tint, EQ, and star. */
    private final class Row extends View implements Theme.Themed {
        private static final float THUMB_X = 16f, THUMB_Y = 16f, THUMB_SIZE = 44f, THUMB_R = 10f;
        private static final float TEXT_X = 74f, MAX_TEXT_W = 226f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final RectF thumbRect = new RectF(THUMB_X, THUMB_Y, THUMB_X + THUMB_SIZE, THUMB_Y + THUMB_SIZE);
        private final RectF borderRect = new RectF(THUMB_X + 0.5f, THUMB_Y + 0.5f,
                THUMB_X + THUMB_SIZE - 0.5f, THUMB_Y + THUMB_SIZE - 0.5f);
        private final Runnable dismissConfirm = () -> setConfirm(false);
        int freq;
        boolean am, fav, active, confirm, showDivider;
        float downX;
        private float confirmT, activeT;
        private ValueAnimator confirmAnim, activeAnim;
        private String title = "", sub = "", stationName = "";
        private Bitmap boundBmp;
        private boolean logoDirty;

        Row(Context c) {
            super(c);
            setClickable(true);
            setLongClickable(true);
            setSoundEffectsEnabled(false);
            setHapticFeedbackEnabled(false);
            thumbPaint.setColor(0xFFFFFFFF);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1f);
        }

        @Override public boolean hasOverlappingRendering() { return false; }

        void set(RadioStationStore.Station s, boolean on, boolean divider) {
            String nextName = s.name != null ? s.name : "";
            boolean keyChanged = s.freq != freq || s.am() != am || !nextName.equals(stationName);
            if (!keyChanged && fav == s.favorite && active == on && showDivider == divider) return;
            if (s.freq != freq || s.am() != am) setConfirmImmediate(false);
            freq = s.freq;
            am = s.am();
            fav = s.favorite;
            boolean activeChanged = active != on;
            active = on;
            showDivider = divider;
            stationName = nextName;
            String f = formatFreq(freq, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM)
                    + (am ? " kHz" : " MHz");
            title = Ui.fit(s.named() ? s.name : f, rowNameP, MAX_TEXT_W);
            sub = s.named() ? f : "";
            if (keyChanged) {
                if (activeAnim != null) activeAnim.cancel();
                activeT = on ? 1f : 0f;
                logoDirty = false;
                boundBmp = null;
                // Eagerly resolve RAM-cached logo / enqueue background prep ahead of frame 0 onDraw.
                bindLogo();
            } else if (activeChanged) {
                animateActive(on);
            }
            invalidate();
        }

        private void animateActive(boolean on) {
            if (activeAnim != null) activeAnim.cancel();
            if (!allowChildAnim()) {
                activeT = on ? 1f : 0f;
                return;
            }
            activeAnim = ValueAnimator.ofFloat(activeT, on ? 1f : 0f).setDuration(220L);
            activeAnim.setInterpolator(Ui.OUT);
            activeAnim.addUpdateListener(a -> {
                activeT = (float) a.getAnimatedValue();
                invalidate();
            });
            activeAnim.start();
        }

        void refreshLogo() {
            if (freq <= 0) return;
            logoDirty = false;
            if (bindLogo()) invalidate();
        }

        private boolean bindLogo() {
            RadioLogoStore.LogoResult res = logos.resolveOrEnqueue(am, freq, stationName);
            Bitmap next = res != null ? res.bitmap : null;
            if (next == boundBmp) return false;
            boundBmp = (next != null && !next.isRecycled() && next.getWidth() > 0 && next.getHeight() > 0)
                    ? next : null;
            return true;
        }

        void scheduleAutoDismiss() {
            removeCallbacks(dismissConfirm);
            postDelayed(dismissConfirm, 4000);
        }

        void setConfirmImmediate(boolean on) {
            removeCallbacks(dismissConfirm);
            if (confirmAnim != null) confirmAnim.cancel();
            confirm = on;
            confirmT = on ? 1f : 0f;
            invalidate();
        }

        void setConfirm(boolean on) {
            if (!on) removeCallbacks(dismissConfirm);
            if (confirm == on) return;
            confirm = on;
            if (confirmAnim != null) confirmAnim.cancel();
            if (!isShown()) {
                confirmT = on ? 1f : 0f;
                invalidate();
                return;
            }
            confirmAnim = ValueAnimator.ofFloat(confirmT, on ? 1f : 0f)
                    .setDuration(on ? 220L : 180L);
            confirmAnim.setInterpolator(on ? Ui.OUT : Ui.IN);
            confirmAnim.addUpdateListener(a -> {
                confirmT = (float) a.getAnimatedValue();
                invalidate();
            });
            confirmAnim.start();
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(dismissConfirm);
            if (confirmAnim != null) confirmAnim.cancel();
            if (activeAnim != null) activeAnim.cancel();
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) downX = e.getX();
            return super.onTouchEvent(e);
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (logoDirty) {
                logoDirty = false;
                bindLogo();
            }
            int w = getWidth(), h = getHeight();
            if (confirmT < 0.99f) {
                float normA = Ui.clamp(1f - confirmT * 1.85f, 0f, 1f);
                if (normA > 0.01f) {
                    boolean sliding = confirmT > 0.001f;
                    if (sliding) {
                        c.save();
                        c.translate(-10f * confirmT, 0f);
                    }
                    if (activeT > 0.01f || isPressed()) {
                        paint.setStyle(Paint.Style.FILL);
                        r.set(4f, 3f, w - 4f, h - 3f);
                        if (activeT > 0.01f) {
                            paint.setColor(Theme.alpha(Theme.over(theme.accentSoft, theme.surface), normA * activeT));
                            c.drawRoundRect(r, 16f, 16f, paint);
                        }
                        if (isPressed()) {
                            paint.setColor(Theme.alpha(theme.fill, normA));
                            c.drawRoundRect(r, 16f, 16f, paint);
                        }
                    }
                    if (showDivider && activeT < 0.5f) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.hairline, normA * (1f - activeT)));
                        c.drawRect(TEXT_X, h - 1f, w - 22f, h, paint);
                    }

                    if (boundBmp != null && !boundBmp.isRecycled()) {
                        thumbPaint.setAlpha(Math.round(255f * normA));
                        c.drawBitmap(boundBmp, null, thumbRect, thumbPaint);
                        borderPaint.setColor(Theme.alpha(theme.hairline, normA));
                        c.drawRoundRect(borderRect, THUMB_R - 0.5f, THUMB_R - 0.5f, borderPaint);
                    } else if (freq > 0) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.fill, normA));
                        c.drawRoundRect(thumbRect, THUMB_R, THUMB_R, paint);
                    }

                    rowNameP.setColor(Theme.alpha(Ui.lerpColor(theme.ink, theme.accent, activeT), normA));
                    rowSubP.setColor(Theme.alpha(theme.ink2, normA));
                    if (sub.isEmpty()) {
                        c.drawText(title, TEXT_X, 45f, rowNameP);
                    } else {
                        c.drawText(title, TEXT_X, 33f, rowNameP);
                        c.drawText(sub, TEXT_X, 55f, rowSubP);
                    }

                    if (active || activeT > 0.01f) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.accent, normA * activeT));
                        float cy = h / 2f;
                        long nowMs = (active && playing) ? SystemClock.uptimeMillis() : 0L;
                        for (int i = 0; i < 3; i++) {
                            float x = 310f + i * 7f;
                            float bh;
                            if (active && playing) {
                                float wave = 0.5f + 0.5f * (float) Math.sin(nowMs * EQ_SPEED_MS[i] + EQ_PHASE[i]);
                                bh = EQ_MIN[i] + (EQ_MAX[i] - EQ_MIN[i]) * wave;
                            } else {
                                bh = EQ_BARS[i] * 0.45f;
                            }
                            r.set(x, cy - bh / 2f, x + 3.5f, cy + bh / 2f);
                            c.drawRoundRect(r, 1.75f, 1.75f, paint);
                        }
                        if (active && playing && RadioPanelView.this.isShown()
                                && !eqAnimScheduled && nowMs >= enterQuietUntilMs) {
                            scheduleEqFrame();
                        }
                    }

                    Bitmap starBmp = fav ? rowStarFilledBmp : rowStarOutlineBmp;
                    if (starBmp != null && !starBmp.isRecycled()) {
                        thumbPaint.setAlpha(Math.round(255f * normA));
                        c.drawBitmap(starBmp, (w - 34f) - starBmp.getWidth() * 0.5f,
                                h * 0.5f - starBmp.getHeight() * 0.5f, thumbPaint);
                    }
                    if (sliding) c.restore();
                }
            }

            if (confirmT > 0.01f) {
                float bgScale = 0.96f + 0.04f * confirmT;
                c.save();
                c.scale(bgScale, bgScale, w / 2f, h / 2f);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.alpha(theme.surface2, confirmT));
                r.set(4f, 3f, w - 4f, h - 3f);
                c.drawRoundRect(r, 16f, 16f, paint);
                c.restore();

                float textA = Ui.clamp((confirmT - 0.15f) / 0.85f, 0f, 1f);
                if (textA > 0.01f) {
                    float textDx = 10f * (1f - confirmT);
                    rowConfirmTitleP.setColor(Theme.alpha(theme.ink, textA));
                    rowConfirmSubP.setColor(Theme.alpha(theme.ink2, textA));
                    c.drawText("Remove station?", 22f + textDx, 33f, rowConfirmTitleP);
                    c.drawText("Tap elsewhere to keep", 22f + textDx, 55f, rowConfirmSubP);
                }

                float pillA = Ui.clamp((confirmT - 0.08f) / 0.92f, 0f, 1f);
                if (pillA > 0.01f) {
                    float pillDx = 28f * (1f - confirmT);
                    c.save();
                    c.clipRect(4f, 3f, w - 4f, h - 3f);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(Theme.alpha(theme.red, pillA));
                    r.set(w - 120f + pillDx, 16f, w - 16f + pillDx, h - 16f);
                    c.drawRoundRect(r, 22f, 22f, paint);
                    rowBtnP.setColor(Theme.alpha(0xFFFFFFFF, pillA));
                    c.drawText("Remove", w - 68f + pillDx, 43.5f, rowBtnP);
                    c.restore();
                }
            }

            paint.setAlpha(255);
            thumbPaint.setAlpha(255);
            borderPaint.setAlpha(255);
            rowNameP.setAlpha(255);
            rowSubP.setAlpha(255);
            rowConfirmTitleP.setAlpha(255);
            rowConfirmSubP.setAlpha(255);
            rowBtnP.setAlpha(255);
        }
    }

}
