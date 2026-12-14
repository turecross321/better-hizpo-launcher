package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextPaint;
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
    private static final float[] EQ_SPEED = {0.26f, 0.34f, 0.29f};
    private static final float[] EQ_PHASE = {0f, 1.9f, 3.7f};

    private static final int PH_IDLE = 0, PH_AMS = 1, PH_NAMES = 2, PH_DONE = 3;
    private static final long NAME_DWELL_MS = 3800, NAME_EARLY_MS = 450, AMS_START_MS = 8000, AMS_MAX_MS = 90000;
    private static final int TRANSPORT_SEEK_DOWN_X = 88, TRANSPORT_PLAY_X = 196,
            TRANSPORT_SEEK_UP_X = 312;
    private static final long SONG_MEMORY_MS = 5 * 60 * 1000L, SONG_FEEDBACK_MS = 2500L;
    private static final long QUALITY_SETTLE_AFTER_TUNE_MS = 1200L, QUALITY_SETTLE_AFTER_METER_MS = 300L;

    private final Actions actions;
    private final RadioStationStore store;
    private final RadioLogoStore logos;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final Hero hero;
    private final CardView rightCard;
    private final SignalStatusView signalStatus;
    private final StarButton star;
    private final Btn savedBtn, more, seekDown, playPause, seekUp, cancelBtn, emptyCta;
    private final SmartPill smartPill;
    private final Seg filterSeg;
    private final Banner banner;
    private final FrameLayout listClip;
    private final BounceScrollView scroll;
    private final LinearLayout listBox;
    private final EmptyView empty;
    private final View catcher;
    private TunerSheet tunerSheet;
    private SavedSongsSheet savedSongsSheet;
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

    // Cached deduplicated FM station count for O(1) SmartPill evaluation
    private int fmDedupVersion = -1, fmDedupCount;

    // The list as it was last built, so that it is only built again when something that shows in it has changed
    private int listVersion = -1, listActive = -1;
    private boolean listAm, listFav;
    private int eqTick;
    private Row activeRow;
    private final Runnable eqAnim = new Runnable() {
        @Override public void run() {
            if (!playing || activeRow == null || !isShown()) return;
            eqTick++;
            activeRow.invalidate();
            ui.postDelayed(this, 40L);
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
        setClipChildren(false);

        // Left Now Playing card & Right Stations Directory card
        hero = Ui.place(this, new Hero(c), LX, LY, LW, LH);
        rightCard = Ui.place(this, new CardView(c), RX, LY, RW, LH);

        // Left card top bar: borderless signal status, saved songs, favorite star, tuner options trigger
        signalStatus = Ui.place(this, new SignalStatusView(c), 40, 28, 200, 56);
        savedBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_music, 22).radius(28), 252, 28, 56, 56);
        savedBtn.setContentDescription("Saved songs");
        star = Ui.place(this, new StarButton(c), 320, 28, 56, 56);
        star.setContentDescription("Favourite");
        star.setOnClickListener(v -> toggleCurrentFavorite());
        more = Ui.place(this, new Btn(c).icon(R.drawable.ic_more, 26), 388, 28, 56, 56);
        more.setContentDescription("Tuner options");

        // Left card contextual SmartPill (mutually exclusive: feedback / Spotify / Finding music)
        smartPill = Ui.place(this, new SmartPill(c), LX + (LW - PILL_MIN_W) / 2, PILL_Y, PILL_MIN_W, PILL_H);
        smartPill.setVisibility(GONE);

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
            actions.seek(false);
        });
        seekUp.setOnClickListener(v -> {
            userAction();
            actions.seek(true);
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

        listClip = Ui.place(this, new FrameLayout(c), LIST_X, LIST_Y, LIST_W, LIST_BOTTOM - LIST_Y);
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
        listClip.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        listBox = new LinearLayout(c);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setPadding(0, 0, 0, 24);
        listBox.setClipChildren(true);
        listBox.setClipToPadding(true);
        scroll.addView(listBox, new FrameLayout.LayoutParams(LIST_W, ViewGroup.LayoutParams.WRAP_CONTENT));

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

    void setPlaying(boolean on) {
        if (playing == on) return;
        playing = on;
        playPause.iconDrawable(on ? R.drawable.ic_pause : R.drawable.ic_play);
        updateEqAnim();
        if (activeRow != null) activeRow.invalidate();
        refreshHero();
    }

    private void updateEqAnim() {
        ui.removeCallbacks(eqAnim);
        if (playing && activeRow != null && isShown()) {
            ui.postDelayed(eqAnim, 40L);
        }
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

    private SavedSongsSheet ensureSavedSongsSheet() {
        if (savedSongsSheet != null) return savedSongsSheet;
        savedSongsSheet = Ui.place(this, new SavedSongsSheet(getContext()), LX, LY, LW, LH);
        savedSongsSheet.setVisibility(GONE);
        return savedSongsSheet;
    }

    private void openTuner() {
        TunerSheet sheet = ensureTunerSheet();
        if (sheet.getVisibility() == VISIBLE) return;
        if (savedSongsSheet != null) {
            savedSongsSheet.animate().cancel();
            savedSongsSheet.setVisibility(GONE);
        }
        sheet.set(state, phase == PH_AMS || phase == PH_NAMES);
        updateTunerReadout();
        catcher.setVisibility(VISIBLE);
        sheet.animate().cancel();
        sheet.setAlpha(0f);
        sheet.setTranslationY(12f);
        sheet.setVisibility(VISIBLE);
        sheet.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(Ui.OUT)
                .withLayer().withEndAction(null).start();
    }

    private void openSavedSongs() {
        SavedSongsSheet sheet = ensureSavedSongsSheet();
        if (sheet.getVisibility() == VISIBLE) return;
        if (tunerSheet != null) {
            tunerSheet.animate().cancel();
            tunerSheet.setVisibility(GONE);
        }
        sheet.refresh();
        catcher.setVisibility(VISIBLE);
        sheet.animate().cancel();
        sheet.setAlpha(0f);
        sheet.setTranslationY(12f);
        sheet.setVisibility(VISIBLE);
        sheet.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(Ui.OUT)
                .withLayer().withEndAction(null).start();
    }

    void closeMenu() {
        catcher.setVisibility(GONE);
        if (tunerSheet != null) {
            tunerSheet.animate().cancel();
            tunerSheet.setVisibility(GONE);
        }
        if (savedSongsSheet != null) {
            savedSongsSheet.animate().cancel();
            savedSongsSheet.setVisibility(GONE);
        }
    }

    void update(RadioController.State s) {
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
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.bg);
        more.colors(t.fill, t.fillActive, t.ink);
        more.badgeColor(t.accent);
        for (Btn b : new Btn[]{seekDown, seekUp}) b.colors(t.fill, t.fillActive, t.ink);
        playPause.colors(t.accent, Ui.lerpColor(t.accent, 0xFF000000, .15f), 0xFFFFFFFF);
        cancelBtn.colors(t.surface, t.fillActive, t.ink);
        emptyCta.colors(t.accent, Ui.lerpColor(t.accent, 0xFF000000, .15f), 0xFFFFFFFF);
        hero.applyTheme(t);
        rightCard.applyTheme(t);
        signalStatus.applyTheme(t);
        star.applyTheme(t);
        smartPill.applyTheme(t);
        filterSeg.applyTheme(t);
        banner.applyTheme(t);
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
        refreshAll();
    }

    @Override protected void onDetachedFromWindow() {
        store.removeListener(storeChanged);
        logos.removeListener(logosChanged);
        cancelSweep(true);
        ui.removeCallbacks(storeRefresh);
        ui.removeCallbacks(clearPreview);
        ui.removeCallbacks(signalTick);
        cancelQualityRecord();
        ui.removeCallbacks(songExpire);
        ui.removeCallbacks(clearSongFeedback);
        seekDown.animate().cancel();
        playPause.animate().cancel();
        seekUp.animate().cancel();
        ui.removeCallbacks(eqAnim);
        super.onDetachedFromWindow();
    }

    @Override protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (ui == null || changed != this) return;
        if (visibility == VISIBLE) {
            onSignalTick();
            updateEqAnim();
            if (spottedSong != null && (SystemClock.uptimeMillis() - spottedAtMs) >= SONG_MEMORY_MS) {
                clearSpottedSong();
            }
            refreshHero();
            return;
        }
        // The page is left (or a stream of name sweeps would go on tuning behind another screen)
        ui.removeCallbacks(eqAnim);
        ui.removeCallbacks(signalTick);
        cancelQualityRecord();
        cancelSweep(true);
        closeMenu();
    }

    private void onStoreChanged() {
        if (phase == PH_NAMES && !qLearned && !qHadName && qi < queue.size()) {
            String stored = store.nameFor(false, queue.get(qi));
            if (!stored.isEmpty()) markStepLearned(stored);
        }
        refreshAll();
    }

    private void onLogosChanged() {
        hero.refreshLogo();
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).refreshLogo();
        }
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
            actions.search(up);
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
        store.learn(am, f, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM, state.ps);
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
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, false);
        ui.postDelayed(doneClear, ms);
    }

    private void clearDone() {
        if (phase != PH_DONE) return;
        phase = PH_IDLE;
        showBanner(false, false);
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
        refreshHero();
        if (tunerSheet != null) tunerSheet.set(state, false);
    }

    private void showBanner(boolean on, boolean cancel) {
        banner.setVisibility(on ? VISIBLE : GONE);
        cancelBtn.setVisibility(on && cancel ? VISIBLE : GONE);
        int y = on ? BANNER_Y + BANNER_H + 10 : LIST_Y;
        Ui.move(listClip, LIST_X, y, LIST_W, LIST_BOTTOM - y);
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
            ui.postDelayed(signalTick, delay);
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
                smartPill.setVisibility(VISIBLE);
            } else if (spottedSong != null && phase == PH_IDLE && !state.scanning
                    && state.freq == spottedFreq && state.band == spottedBand) {
                smartPill.setSpotify(spottedSong);
                smartPill.setVisibility(VISIBLE);
            } else {
                smartPill.clear();
                smartPill.setVisibility(GONE);
            }
        } else {
            smartPill.clear();
            smartPill.setVisibility(GONE);
        }

        star.set(f > 0 && store.isChannelFavorite(am, f), f > 0);
        signalStatus.set(signalMeter.level(), state.freq > 0, signalMeter.isScanning(), viewAm);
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
        SongSpotter.Song parsed = SongSpotter.parse(rtInput, stationLabel);
        if (parsed != null) {
            boolean sameSong = spottedSong != null
                    && spottedSong.artist.equals(parsed.artist)
                    && spottedSong.title.equals(parsed.title);
            spottedSong = parsed;
            spottedFreq = s.freq;
            spottedBand = s.band;
            spottedAtMs = now;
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

    private void onSpotifyPillTap() {
        if (spottedSong == null || songFeedback != null) return;
        SongSpotter.PlayOutcome outcome = SongSpotter.play(getContext(), spottedSong);
        switch (outcome) {
            case NATIVE_SPOTIFY:
                songFeedback = "Opening Spotify\u2026";
                break;
            case AA_VOICE:
                songFeedback = "Ask Android Auto\u2026";
                break;
            default:
                songFeedback = "Saved song";
                break;
        }
        ui.removeCallbacks(clearSongFeedback);
        ui.postDelayed(clearSongFeedback, SONG_FEEDBACK_MS);
        refreshHero();
    }

    private void refreshList(boolean force) {
        int v = store.version();
        int active = state.freq > 0 && isAm(state.band, state.freq) == viewAm ? state.freq : 0;
        if (!force && v == listVersion && viewAm == listAm && filterFav == listFav && active == listActive) return;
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
        }
        List<RadioStationStore.Station> shown = new ArrayList<>(all.size());
        int[] freqs = new int[all.size()];
        boolean[] favs = new boolean[all.size()];
        int favCount = 0;
        for (int i = 0; i < all.size(); i++) {
            RadioStationStore.Station s = all.get(i);
            freqs[i] = s.freq;
            favs[i] = s.favorite;
            if (s.favorite) favCount++;
            if (!filterFav || s.favorite) shown.add(s);
        }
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
        scroll.setVisibility(none ? INVISIBLE : VISIBLE);
        empty.setVisibility(none ? VISIBLE : GONE);
        empty.set(filterFav);
        emptyCta.setVisibility(none && !filterFav ? VISIBLE : GONE);

        if (activeChanged && activeIndex >= 0 && SystemClock.uptimeMillis() - lastScrollTouch > 4000) {
            final int y = Math.max(0, activeIndex * ROW_H - 2 * ROW_H);
            // after the rows have been laid out, or the scroll range is still the old one
            if (isShown()) scroll.postDelayed(() -> scroll.smoothScrollTo(0, y), 100);
            else scroll.postDelayed(() -> scroll.scrollTo(0, y), 100);
        } else if (activeChanged && activeIndex < 0) {
            scroll.scrollTo(0, 0);
        }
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
        private static final float LOGO_X = 190f, LOGO_Y = 84f, LOGO_SIZE = 72f, LOGO_R = 18f;

        private final CardDrawable card = new CardDrawable(22);
        private final Paint logoPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint logoBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF logoRect = new RectF(LOGO_X, LOGO_Y, LOGO_X + LOGO_SIZE, LOGO_Y + LOGO_SIZE);
        private final RectF logoBorderRect = new RectF(LOGO_X + 0.5f, LOGO_Y + 0.5f,
                LOGO_X + LOGO_SIZE - 0.5f, LOGO_Y + LOGO_SIZE - 0.5f);
        private final Matrix logoMatrix = new Matrix();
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
            boundLogoBmp = next;
            if (next != null && next.getWidth() > 0 && next.getHeight() > 0) {
                BitmapShader shader = new BitmapShader(next, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float k = LOGO_SIZE / (float) next.getWidth();
                logoMatrix.setScale(k, k);
                logoMatrix.postTranslate(LOGO_X, LOGO_Y);
                shader.setLocalMatrix(logoMatrix);
                logoPaint.setShader(shader);
            } else {
                logoPaint.setShader(null);
            }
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
            if (boundLogoBmp != null) {
                logoPaint.setColor(0xFFFFFFFF);
                c.drawRoundRect(logoRect, LOGO_R, LOGO_R, logoPaint);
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

    /** Unified contextual SmartPill below RadioText: Feedback / Spotify. */
    private final class SmartPill extends View implements Theme.Themed {
        static final int MODE_NONE = 0, MODE_FEEDBACK = 1, MODE_SPOTIFY = 2;
        private static final float PAD_L = 16f, PAD_R = 18f, DOT_R = 4.5f, DOT_GAP = 9f;
        private static final float ICON_S = 18f, ICON_GAP = 8f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint tp = Ui.text(Ui.BOLD, 16f);
        private final RectF r = new RectF();
        private final Drawable musicIcon;
        private final float dy;

        private int mode = MODE_NONE;
        private String rawLabel = "";
        private String fittedLabel = "";
        private float textW;

        SmartPill(Context c) {
            super(c);
            musicIcon = c.getDrawable(R.drawable.ic_music).mutate();
            Paint.FontMetrics fm = tp.getFontMetrics();
            dy = -(fm.ascent + fm.descent) / 2f;
            Ui.press(this);
            setClickable(true);
            setOnClickListener(v -> {
                if (mode == MODE_SPOTIFY) onSpotifyPillTap();
            });
        }

        void clear() {
            if (mode == MODE_NONE) return;
            mode = MODE_NONE;
            rawLabel = "";
            fittedLabel = "";
        }

        void setFeedback(String feedback) {
            applyState(MODE_FEEDBACK, feedback);
        }

        void setSpotify(SongSpotter.Song song) {
            String next;
            if (song.artist.isEmpty()) next = "Save song \u00b7 " + song.title;
            else if (song.title.isEmpty()) next = "Save song \u00b7 " + song.artist;
            else next = "Save song \u00b7 " + song.artist + " \u2013 " + song.title;
            applyState(MODE_SPOTIFY, next);
        }

        private void applyState(int nextMode, String nextLabel) {
            if (nextMode == mode && nextLabel.equals(rawLabel)) return;
            mode = nextMode;
            rawLabel = nextLabel;
            setClickable(nextMode != MODE_FEEDBACK);

            float overhead;
            if (nextMode == MODE_FEEDBACK || nextMode == MODE_SPOTIFY) {
                overhead = PAD_L + DOT_R * 2f + DOT_GAP + PAD_R;
            } else {
                overhead = PAD_L + ICON_S + ICON_GAP + PAD_R;
            }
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
            boolean greenStyle = mode == MODE_FEEDBACK || mode == MODE_SPOTIFY;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Theme.over(greenStyle ? theme.greenSoft : theme.accentSoft, theme.surface));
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
            if (greenStyle) paint.setColor(theme.greenBorder);
            else paint.setColor(Theme.alpha(theme.accent, 0.22f));
            r.set(half, half, w - half, h - half);
            c.drawRoundRect(r, rad - half, rad - half, paint);

            if (greenStyle) {
                float contentW = DOT_R * 2f + DOT_GAP + textW;
                float startX = (w - contentW) / 2f;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(theme.green);
                c.drawCircle(startX + DOT_R, h / 2f, DOT_R, paint);
                tp.setColor(theme.ink);
                c.drawText(fittedLabel, startX + DOT_R * 2f + DOT_GAP, h / 2f + dy, tp);
            } else {
                float contentW = ICON_S + ICON_GAP + textW;
                float startX = (w - contentW) / 2f;
                int mx = Math.round(startX);
                int iy = Math.round(h / 2f - ICON_S / 2f);
                musicIcon.setTint(theme.accent);
                musicIcon.setBounds(mx, iy, mx + (int) ICON_S, iy + (int) ICON_S);
                musicIcon.draw(c);

                float textX = startX + ICON_S + ICON_GAP;
                tp.setColor(theme.accent);
                c.drawText(fittedLabel, textX, h / 2f + dy, tp);
            }
        }
    }

    /** CarPlay/iOS-style segmented control with neutral elevated thumb. */
    private final class Seg extends View implements Theme.Themed {
        private final String[] labels;
        private int sel;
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

        void select(int i) {
            if (sel == i) return;
            sel = i;
            invalidate();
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
            float l = 4f + sel * seg, rr = 4f + (sel + 1) * seg;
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
                tp.setColor(i == sel ? theme.ink : theme.ink2);
                c.drawText(labels[i], 4f + (i + .5f) * seg, h / 2f + dy, tp);
            }
        }
    }

    /** The favourite toggle of the station on air: a round button with a star drawn on it. */
    private final class StarButton extends View implements Theme.Themed {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private boolean fav, enabled = true;

        StarButton(Context c) {
            super(c);
            Ui.press(this);
            setClickable(true);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        void set(boolean on, boolean can) {
            if (fav == on && enabled == can) return;
            fav = on;
            enabled = can;
            invalidate();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            starPath(path, w / 2f, h / 2f + 1f, 14.5f);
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
            if (fav) {
                paint.setColor(theme.amber);
                c.drawPath(path, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(2.4f);
                paint.setColor(enabled ? theme.ink2 : theme.ink3);
                c.drawPath(path, paint);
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

    /** Full-card SavedSongsSheet overlay inside Left Card: scrollable list of saved spotted songs. */
    private final class SavedSongsSheet extends FrameLayout implements Theme.Themed {
        private static final int ROW_H = 68;
        private final CardDrawable card = new CardDrawable(26);
        private final TextPaint titleP = Ui.text(Ui.BOLD, 22);
        private final TextPaint emptyTitle = Ui.text(Ui.BOLD, 18), emptySub = Ui.text(Ui.REGULAR, 14);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Btn clearBtn, doneBtn;
        private final BounceScrollView songScroll;
        private final LinearLayout songList;
        private final View emptyBox;
        private final SavedSongsStore songStore;
        private final Runnable storeObserver = this::refresh;

        SavedSongsSheet(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);
            songStore = SavedSongsStore.shared(c);

            clearBtn = Ui.place(this, new Btn(c).label("Clear", Ui.text(Ui.BOLD, 15)).radius(24),
                    240, 20, 88, 48);
            clearBtn.setOnClickListener(v -> songStore.clear());

            doneBtn = Ui.place(this, new Btn(c).label("Done", Ui.text(Ui.BOLD, 16)).radius(24),
                    340, 20, 88, 48);
            doneBtn.setOnClickListener(v -> closeMenu());

            songScroll = Ui.place(this, new BounceScrollView(c), 24, 92, 404, 468);
            songScroll.setVerticalScrollBarEnabled(false);
            songList = new LinearLayout(c);
            songList.setOrientation(LinearLayout.VERTICAL);
            songScroll.addView(songList, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            emptyTitle.setTextAlign(Paint.Align.CENTER);
            emptySub.setTextAlign(Paint.Align.CENTER);
            emptyBox = Ui.place(this, new View(c) {
                @Override protected void onDraw(Canvas canvas) {
                    float cx = getWidth() * 0.5f;
                    canvas.drawText("No saved songs yet", cx, 180f, emptyTitle);
                    canvas.drawText("Tap a spotted song to save it here.", cx, 210f, emptySub);
                }
            }, 24, 92, 404, 468);

            applyTheme(theme);
        }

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
            List<SongSpotter.Song> items = songStore.list();
            boolean hasItems = !items.isEmpty();
            clearBtn.setVisibility(hasItems ? VISIBLE : GONE);
            songScroll.setVisibility(hasItems ? VISIBLE : GONE);
            emptyBox.setVisibility(hasItems ? GONE : VISIBLE);
            songList.removeAllViews();
            Context c = getContext();
            for (int i = 0; i < items.size(); i++) {
                SongSpotter.Song song = items.get(i);
                songList.addView(new SavedSongRow(c, song, i < items.size() - 1),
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
            c.drawText("Saved songs", 24f, 52f, titleP);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.hairline);
            c.drawRect(24f, 80f, 428f, 81f, paint);
        }

        private final class SavedSongRow extends FrameLayout implements Theme.Themed {
            private final SongSpotter.Song song;
            private final boolean showHairline;
            private final TextPaint mainP = Ui.text(Ui.BOLD, 16);
            private final TextPaint subP = Ui.text(Ui.REGULAR, 13.5f);
            private final Paint rowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Btn delBtn;
            private String mainText = "", subText = "";

            SavedSongRow(Context c, SongSpotter.Song song, boolean showHairline) {
                super(c);
                this.song = song;
                this.showHairline = showHairline;
                setWillNotDraw(false);
                setClickable(true);
                Ui.press(this);
                setOnClickListener(v -> {
                    SongSpotter.play(getContext(), song);
                    closeMenu();
                });
                delBtn = Ui.place(this, new Btn(c).label("\u00d7", Ui.text(Ui.BOLD, 18)).radius(18),
                        362, 16, 36, 36);
                delBtn.setContentDescription("Remove saved song");
                delBtn.setOnClickListener(v -> songStore.remove(song));
                applyTheme(theme);
            }

            @Override public void applyTheme(Theme t) {
                mainP.setColor(t.ink);
                subP.setColor(t.ink2);
                delBtn.colors(t.fill, t.fillActive, t.ink2);
                invalidate();
            }

            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                float avail = Math.max(80f, w - 60f);
                String primary = !song.title.isEmpty() ? song.title : song.artist;
                String secondary;
                if (!song.artist.isEmpty() && !song.title.isEmpty()) {
                    secondary = song.stationName.isEmpty() ? song.artist : (song.artist + " \u00b7 " + song.stationName);
                } else {
                    secondary = song.stationName;
                }
                mainText = Ui.fit(primary, mainP, avail);
                subText = Ui.fit(secondary, subP, avail);
            }

            @Override protected void onDraw(Canvas c) {
                c.drawText(mainText, 4f, 30f, mainP);
                if (!subText.isEmpty()) c.drawText(subText, 4f, 52f, subP);
                if (showHairline) {
                    rowPaint.setStyle(Paint.Style.FILL);
                    rowPaint.setColor(theme.hairline);
                    c.drawRect(4f, getHeight() - 1f, getWidth() - 4f, getHeight(), rowPaint);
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

        void set(boolean loc, boolean stereo, boolean rds) {
            if (values[0] == loc && values[1] == stereo && values[2] == rds) return;
            values[0] = loc;
            values[1] = stereo;
            values[2] = rds;
            invalidate();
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

                boolean on = values[i];
                paint.setColor(on ? theme.accent : theme.fillActive);
                r.set(336f, cy - 14f, 386f, cy + 14f);
                c.drawRoundRect(r, 14f, 14f, paint);

                paint.setColor(0xFFFFFFFF);
                c.drawCircle(on ? 372f : 350f, cy, 11f, paint);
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
        private final Matrix thumbMatrix = new Matrix();
        private final Path star = new Path();
        private final Runnable dismissConfirm = () -> setConfirm(false);
        int freq;
        boolean am, fav, active, confirm, showDivider;
        float downX;
        private float confirmT;
        private ValueAnimator confirmAnim;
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

        void set(RadioStationStore.Station s, boolean on, boolean divider) {
            if (s.freq != freq || s.am() != am) setConfirmImmediate(false);
            String nextName = s.name != null ? s.name : "";
            boolean keyChanged = s.freq != freq || s.am() != am || !nextName.equals(stationName);
            freq = s.freq;
            am = s.am();
            fav = s.favorite;
            active = on;
            showDivider = divider;
            stationName = nextName;
            String f = formatFreq(freq, am ? RadioStationStore.BAND_AM : RadioStationStore.BAND_FM)
                    + (am ? " kHz" : " MHz");
            title = Ui.fit(s.named() ? s.name : f, rowNameP, MAX_TEXT_W);
            sub = s.named() ? f : "";
            if (keyChanged) {
                logoDirty = true;
                boundBmp = null;
                thumbPaint.setShader(null);
            }
            invalidate();
        }

        void refreshLogo() {
            if (freq <= 0) return;
            logoDirty = true;
            invalidate();
        }

        private boolean bindLogo() {
            RadioLogoStore.LogoResult res = logos.resolveOrEnqueue(am, freq, stationName);
            Bitmap next = res != null ? res.bitmap : null;
            if (next == boundBmp) return false;
            boundBmp = next;
            if (next != null && next.getWidth() > 0 && next.getHeight() > 0) {
                BitmapShader shader = new BitmapShader(next, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                float k = THUMB_SIZE / (float) next.getWidth();
                thumbMatrix.setScale(k, k);
                thumbMatrix.postTranslate(THUMB_X, THUMB_Y);
                shader.setLocalMatrix(thumbMatrix);
                thumbPaint.setShader(shader);
            } else {
                thumbPaint.setShader(null);
            }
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
            super.onDetachedFromWindow();
        }

        @Override public void applyTheme(Theme t) {
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            starPath(star, w - 34f, h / 2f, 12f);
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
                    if (active || isPressed()) {
                        paint.setStyle(Paint.Style.FILL);
                        r.set(4f, 3f, w - 4f, h - 3f);
                        if (active) {
                            paint.setColor(Theme.alpha(Theme.over(theme.accentSoft, theme.surface), normA));
                            c.drawRoundRect(r, 16f, 16f, paint);
                        }
                        if (isPressed()) {
                            paint.setColor(Theme.alpha(theme.fill, normA));
                            c.drawRoundRect(r, 16f, 16f, paint);
                        }
                    } else if (showDivider) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.hairline, normA));
                        c.drawRect(TEXT_X, h - 1f, w - 22f, h, paint);
                    }

                    if (boundBmp != null) {
                        thumbPaint.setAlpha(Math.round(255f * normA));
                        c.drawRoundRect(thumbRect, THUMB_R, THUMB_R, thumbPaint);
                        borderPaint.setColor(Theme.alpha(theme.hairline, normA));
                        c.drawRoundRect(borderRect, THUMB_R - 0.5f, THUMB_R - 0.5f, borderPaint);
                    } else if (freq > 0) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.fill, normA));
                        c.drawRoundRect(thumbRect, THUMB_R, THUMB_R, paint);
                    }

                    rowNameP.setColor(Theme.alpha(active ? theme.accent : theme.ink, normA));
                    rowSubP.setColor(Theme.alpha(theme.ink2, normA));
                    if (sub.isEmpty()) {
                        c.drawText(title, TEXT_X, 45f, rowNameP);
                    } else {
                        c.drawText(title, TEXT_X, 33f, rowNameP);
                        c.drawText(sub, TEXT_X, 55f, rowSubP);
                    }

                    if (active) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.accent, normA));
                        float cy = h / 2f;
                        for (int i = 0; i < 3; i++) {
                            float x = 310f + i * 7f;
                            float bh;
                            if (playing) {
                                float wave = 0.5f + 0.5f * (float) Math.sin(eqTick * EQ_SPEED[i] + EQ_PHASE[i]);
                                bh = EQ_MIN[i] + (EQ_MAX[i] - EQ_MIN[i]) * wave;
                            } else {
                                bh = EQ_BARS[i] * 0.45f;
                            }
                            r.set(x, cy - bh / 2f, x + 3.5f, cy + bh / 2f);
                            c.drawRoundRect(r, 1.75f, 1.75f, paint);
                        }
                    }

                    if (fav) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(Theme.alpha(theme.amber, normA));
                    } else {
                        paint.setStyle(Paint.Style.STROKE);
                        paint.setStrokeWidth(2.0f);
                        paint.setStrokeJoin(Paint.Join.ROUND);
                        paint.setColor(Theme.alpha(theme.ink3, 0.55f * normA));
                    }
                    c.drawPath(star, paint);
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
