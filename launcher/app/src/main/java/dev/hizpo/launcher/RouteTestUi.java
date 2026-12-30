package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * UI components and async route catalog for offline test drives:
 * {@link #loadRoutesAsync}, {@link SpeedBar}, {@link #showPicker}, {@link HudBar}, and {@link #showSummary}.
 */
final class RouteTestUi {
    private RouteTestUi() {}

    static final float[] SPEEDS = {0.5f, 1f, 1.5f, 2f};
    static final String[] SPEED_LABELS = {"0.5\u00d7", "1\u00d7", "1.5\u00d7", "2\u00d7"};

    static final class RouteEntry {
        final String asset;
        final String name;
        final float lengthKm;
        final int turnCount;

        RouteEntry(String asset, String name, float lengthKm, int turnCount) {
            this.asset = asset;
            this.name = name;
            this.lengthKm = lengthKm;
            this.turnCount = turnCount;
        }

        String summary() {
            return String.format(Locale.US, "%.1f km \u00b7 %d %s", lengthKm, turnCount,
                    turnCount == 1 ? "turn" : "turns");
        }
    }

    static int speedIndex(float speed) {
        int best = 1;
        float bestDiff = Float.MAX_VALUE;
        for (int i = 0; i < SPEEDS.length; i++) {
            float d = Math.abs(SPEEDS[i] - speed);
            if (d < bestDiff) {
                bestDiff = d;
                best = i;
            }
        }
        return best;
    }

    static String speedLabel(float speed) {
        for (int i = 0; i < SPEEDS.length; i++) {
            if (Math.abs(SPEEDS[i] - speed) < 0.05f) return SPEED_LABELS[i];
        }
        return String.format(Locale.US, "%.1f\u00d7", speed);
    }

    // ---- Async route catalog -------------------------------------------------------------------

    private static final Object CATALOG_LOCK = new Object();
    private static final List<Consumer<List<RouteEntry>>> PENDING = new ArrayList<>();
    private static List<RouteEntry> cachedRoutes;
    private static boolean catalogLoading;

    /**
     * Loads bundled route metadata from {@code assets/routes/*.json} off the main thread and caches
     * the result for subsequent callers. Always delivers on the main thread.
     */
    static void loadRoutesAsync(Context context, Consumer<List<RouteEntry>> callback) {
        if (callback == null) return;
        final Context app = context.getApplicationContext();
        final Handler main = new Handler(Looper.getMainLooper());
        synchronized (CATALOG_LOCK) {
            if (cachedRoutes != null) {
                List<RouteEntry> ready = cachedRoutes;
                if (Looper.myLooper() == Looper.getMainLooper()) callback.accept(ready);
                else main.post(() -> callback.accept(ready));
                return;
            }
            PENDING.add(callback);
            if (catalogLoading) return;
            catalogLoading = true;
        }
        new Thread(() -> {
            List<RouteEntry> loaded = readCatalog(app);
            List<Consumer<List<RouteEntry>>> waiters;
            synchronized (CATALOG_LOCK) {
                if (!loaded.isEmpty()) cachedRoutes = Collections.unmodifiableList(loaded);
                catalogLoading = false;
                waiters = new ArrayList<>(PENDING);
                PENDING.clear();
            }
            List<RouteEntry> result = cachedRoutes != null ? cachedRoutes : Collections.unmodifiableList(loaded);
            main.post(() -> {
                for (Consumer<List<RouteEntry>> cb : waiters) cb.accept(result);
            });
        }, "RouteCatalog").start();
    }

    private static List<RouteEntry> readCatalog(Context context) {
        List<RouteEntry> out = new ArrayList<>();
        try {
            String[] assets = context.getAssets().list("routes");
            if (assets == null) return out;
            Arrays.sort(assets);
            for (String file : assets) {
                if (!file.endsWith(".json")) continue;
                try (Reader reader = new InputStreamReader(
                        context.getAssets().open("routes/" + file), StandardCharsets.UTF_8)) {
                    RouteReplay route = RouteReplay.read(reader, 1);
                    String name = route.data.name == null || route.data.name.isEmpty()
                            ? file.replace(".json", "") : route.data.name;
                    out.add(new RouteEntry(file, name, route.sim.lengthM / 1000f, route.sim.maneuvers.size()));
                } catch (RuntimeException | IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        }
        return out;
    }

    // ---- 4-segment speed selector --------------------------------------------------------------

    static final class SpeedBar extends View implements Theme.Themed {
        interface Listener { void onSelect(float speed); }

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = Ui.text(Ui.BOLD, 14.5f);
        private final RectF r = new RectF();
        private final Listener listener;
        private int selected = 1;
        private float indicatorPos = 1f;
        private ValueAnimator anim;
        private int trackFill, hairline, activeFill, activeStroke, activeInk, idleInk;

        SpeedBar(Context c, Listener listener) {
            super(c);
            this.listener = listener;
            text.setTextAlign(Paint.Align.CENTER);
            setClickable(true);
            setSoundEffectsEnabled(false);
            applyTheme(Theme.DAY);
        }

        void setSpeed(float speed) {
            setIndex(speedIndex(speed), false);
        }

        float speed() {
            return SPEEDS[selected];
        }

        private void setIndex(int idx, boolean notify) {
            if (idx < 0 || idx >= SPEEDS.length) return;
            boolean changed = selected != idx;
            selected = idx;
            if (anim != null) anim.cancel();
            if (isShown()) {
                anim = ValueAnimator.ofFloat(indicatorPos, idx).setDuration(180);
                anim.setInterpolator(Ui.OUT);
                anim.addUpdateListener(a -> {
                    indicatorPos = (float) a.getAnimatedValue();
                    invalidate();
                });
                anim.start();
            } else {
                indicatorPos = idx;
                invalidate();
            }
            if (changed && notify && listener != null) listener.onSelect(SPEEDS[selected]);
        }

        @Override public void applyTheme(Theme t) {
            trackFill = t.surface2;
            hairline = t.hairline;
            activeFill = t.accentSoft;
            activeStroke = Theme.alpha(t.accent, t.night ? 0.55f : 0.40f);
            activeInk = t.accent;
            idleInk = t.ink2;
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!isEnabled()) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                return true;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                float x = e.getX(), y = e.getY();
                if (x >= 0 && x <= getWidth() && y >= -8 && y <= getHeight() + 8 && getWidth() > 0) {
                    int idx = Math.max(0, Math.min(SPEEDS.length - 1, (int) (x * SPEEDS.length / getWidth())));
                    setIndex(idx, true);
                    performClick();
                }
                return true;
            }
            return super.onTouchEvent(e);
        }

        @Override public boolean performClick() {
            return super.performClick();
        }

        @Override protected void onDetachedFromWindow() {
            if (anim != null) anim.cancel();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            paint.setStyle(Paint.Style.FILL);
            paint.setColor(trackFill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 12f, 12f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(hairline);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 11.5f, 11.5f, paint);

            float segW = w / (float) SPEEDS.length;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(hairline);
            for (int i = 1; i < SPEEDS.length; i++) {
                if (Math.abs(indicatorPos - (i - 1)) < 0.45f || Math.abs(indicatorPos - i) < 0.45f) continue;
                float x = i * segW;
                c.drawRect(x - 0.5f, 10f, x + 0.5f, h - 10f, paint);
            }

            float pillL = indicatorPos * segW + 3f;
            float pillR = (indicatorPos + 1f) * segW - 3f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(activeFill);
            r.set(pillL, 3f, pillR, h - 3f);
            c.drawRoundRect(r, 9.5f, 9.5f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(activeStroke);
            r.set(pillL + 0.5f, 3.5f, pillR - 0.5f, h - 3.5f);
            c.drawRoundRect(r, 9f, 9f, paint);

            Paint.FontMetrics fm = text.getFontMetrics();
            float base = h / 2f - (fm.ascent + fm.descent) / 2f;
            for (int i = 0; i < SPEEDS.length; i++) {
                float cx = (i + 0.5f) * segW;
                text.setColor(i == selected ? activeInk : idleInk);
                c.drawText(SPEED_LABELS[i], cx, base, text);
            }
        }
    }

    // ---- Route Picker Modal --------------------------------------------------------------------

    interface PickerListener {
        void onSelect(RouteEntry entry);
        void onStart(RouteEntry entry);
    }

    static Dialog showPicker(Context context, Theme t, List<RouteEntry> routes,
                             String selectedAsset, boolean fromSummary, PickerListener listener) {
        final Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int cardW = 524, cardH = 500, pad = 12;
        final int headerH = 68, footerH = 74, listH = cardH - headerH - footerH - 2;

        FrameLayout outer = new FrameLayout(context);
        outer.setPadding(pad, pad, pad, pad);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);

        final CardDrawable cardBg = new CardDrawable(24).theme(t);
        FrameLayout card = new FrameLayout(context) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                cardBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas c) {
                cardBg.draw(c);
            }
        };
        card.setWillNotDraw(false);
        // Must clip: the card's children (the scrolling list above all) are cut to their own bounds by this
        // flag. With it off, rows scrolled past the list's edges drew over the header and below the card.
        // `outer` stays unclipped so the card's shadow isn't cut.
        card.setClipChildren(true);
        card.setClipToPadding(true);
        outer.addView(card, new FrameLayout.LayoutParams(cardW, cardH));

        final List<RouteEntry> listData = routes != null ? routes : Collections.emptyList();
        int initialIndex = 0;
        if (selectedAsset != null) {
            for (int i = 0; i < listData.size(); i++) {
                if (listData.get(i).asset.equals(selectedAsset)) {
                    initialIndex = i;
                    break;
                }
            }
        }
        final int[] selected = {listData.isEmpty() ? -1 : initialIndex};

        // Header: title + route count badge + circular close button
        HeaderView header = new HeaderView(context, t, "Choose test drive", listData.size());
        Ui.place(card, header, 0, 0, cardW, headerH);

        CloseBtn close = new CloseBtn(context, t);
        close.setContentDescription("Close");
        close.setOnClickListener(v -> dialog.dismiss());
        Ui.place(card, close, cardW - 22 - 40, (headerH - 40) / 2, 40, 40);

        View topDiv = new View(context);
        topDiv.setBackgroundColor(t.hairline);
        Ui.place(card, topDiv, 0, headerH, cardW, 1);

        // Footer summary + action buttons (declared before rows so rows can update footer)
        final FooterSummary footerSummary = new FooterSummary(context, t);
        Ui.place(card, footerSummary, 22, cardH - footerH, 232, footerH);

        Btn cancelBtn = new Btn(context).label(fromSummary ? "Cancel" : "Done", Ui.text(Ui.BOLD, 15.5f)).radius(13);
        cancelBtn.colors(t.fill, t.fillActive, t.ink2);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        Ui.place(card, cancelBtn, cardW - 22 - 134 - 10 - 94, cardH - footerH + (footerH - 46) / 2, 94, 46);

        Btn startBtn = new Btn(context).label("Start drive", Ui.text(Ui.BOLD, 15.5f)).radius(13);
        if (listData.isEmpty()) {
            startBtn.setEnabled(false);
            startBtn.colors(t.fill, t.fill, t.ink3);
        } else {
            startBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
        }
        startBtn.setOnClickListener(v -> {
            if (selected[0] >= 0 && selected[0] < listData.size()) {
                RouteEntry chosen = listData.get(selected[0]);
                dialog.dismiss();
                if (listener != null) listener.onStart(chosen);
            }
        });
        Ui.place(card, startBtn, cardW - 22 - 134, cardH - footerH + (footerH - 46) / 2, 134, 46);

        View botDiv = new View(context);
        botDiv.setBackgroundColor(t.hairline);
        Ui.place(card, botDiv, 0, cardH - footerH - 1, cardW, 1);

        // Scrollable list of finger-sized 60px rows
        // The list spans y = headerH + 1 .. headerH + 1 + listH == cardH - footerH - 1, i.e. exactly between the
        // top divider and the bottom divider, so clipped rows never reach the header, footer or card corners.
        BounceScrollView scroll = new BounceScrollView(context);
        scroll.setClipChildren(true);
        scroll.setClipToPadding(true);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout rowsCol = new LinearLayout(context);
        rowsCol.setOrientation(LinearLayout.VERTICAL);
        rowsCol.setPadding(0, 6, 0, 6);

        final List<PickerRow> rowViews = new ArrayList<>(listData.size());
        if (listData.isEmpty()) {
            EmptyRow empty = new EmptyRow(context, t, "No offline routes found");
            rowsCol.addView(empty, new LinearLayout.LayoutParams(cardW, 120));
        } else {
            for (int i = 0; i < listData.size(); i++) {
                final int idx = i;
                RouteEntry entry = listData.get(i);
                PickerRow row = new PickerRow(context, t, entry, i > 0, i == selected[0]);
                row.setOnClickListener(v -> {
                    int prev = selected[0];
                    selected[0] = idx;
                    if (prev >= 0 && prev < rowViews.size()) rowViews.get(prev).setActive(false);
                    row.setActive(true);
                    footerSummary.setEntry(entry);
                    if (listener != null) listener.onSelect(entry);
                });
                rowViews.add(row);
                rowsCol.addView(row, new LinearLayout.LayoutParams(cardW, 60));
            }
            footerSummary.setEntry(listData.get(selected[0]));
        }
        scroll.addView(rowsCol, new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT));
        Ui.place(card, scroll, 0, headerH + 1, cardW, listH);

        if (selected[0] > 2) {
            final int scrollTargetY = Math.max(0, selected[0] * 60 - listH / 3);
            scroll.post(() -> scroll.scrollTo(0, scrollTargetY));
        }

        dialog.setContentView(outer);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setDimAmount(0.55f);
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        return dialog;
    }

    private static final class HeaderView extends View {
        private final TextPaint title = Ui.text(Ui.BOLD, 20), badge = Ui.text(Ui.BOLD, 12.5f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final String label, countText;
        private final int badgeFill;
        private final float titleW, badgeW;

        HeaderView(Context c, Theme t, String label, int count) {
            super(c);
            this.label = label;
            this.countText = String.valueOf(count);
            title.setColor(t.ink);
            badge.setColor(t.ink2);
            badgeFill = t.fill;
            titleW = title.measureText(label);
            badgeW = Math.max(28f, badge.measureText(countText) + 16f);
        }

        @Override protected void onDraw(Canvas c) {
            float cy = getHeight() / 2f;
            Paint.FontMetrics tfm = title.getFontMetrics();
            c.drawText(label, 22f, cy - (tfm.ascent + tfm.descent) / 2f, title);

            float bx = 22f + titleW + 10f;
            paint.setColor(badgeFill);
            r.set(bx, cy - 12f, bx + badgeW, cy + 12f);
            c.drawRoundRect(r, 12f, 12f, paint);

            badge.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics bfm = badge.getFontMetrics();
            c.drawText(countText, bx + badgeW / 2f, cy - (bfm.ascent + bfm.descent) / 2f, badge);
        }
    }

    private static final class CloseBtn extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int fill, fillPressed, fg;

        CloseBtn(Context c, Theme t) {
            super(c);
            fill = t.fill;
            fillPressed = t.fillActive;
            fg = t.ink2;
            Ui.press(this);
            setClickable(true);
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, rad = Math.min(cx, cy);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(isPressed() ? fillPressed : fill);
            c.drawCircle(cx, cy, rad, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(2.2f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setColor(fg);
            float d = 5.5f;
            c.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
            c.drawLine(cx - d, cy + d, cx + d, cy - d, paint);
        }
    }

    private static final class PickerRow extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint title = Ui.text(Ui.MEDIUM, 16.5f), meta = Ui.text(Ui.REGULAR, 13f),
                pill = Ui.text(Ui.BOLD, 11.5f);
        private final RectF r = new RectF();
        private final Theme t;
        private final String name, summary;
        private final boolean divider;
        private boolean selected;
        private String fittedName = "";
        private float pillW;

        PickerRow(Context c, Theme t, RouteEntry entry, boolean divider, boolean selected) {
            super(c);
            this.t = t;
            this.name = entry.name;
            this.summary = entry.summary();
            this.divider = divider;
            this.selected = selected;
            pillW = pill.measureText("SELECTED") + 18f;
            Ui.press(this);
            setClickable(true);
        }

        void setActive(boolean selected) {
            if (this.selected == selected) return;
            this.selected = selected;
            refit(getWidth());
            invalidate();
        }

        @Override public void setPressed(boolean pressed) {
            boolean was = isPressed();
            super.setPressed(pressed);
            if (was != pressed) invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            refit(w);
        }

        private void refit(int w) {
            if (w <= 0) return;
            title.setTypeface(selected ? Ui.BOLD : Ui.MEDIUM);
            float avail = w - 26f - 22f - (selected ? pillW + 14f : 0f);
            fittedName = Ui.fit(name, title, Math.max(80f, avail));
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (divider && !selected) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.hairline);
                c.drawRect(22f, 0f, w - 22f, 1f, paint);
            }
            if (selected) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.accentSoft);
                r.set(10f, 3f, w - 10f, h - 3f);
                c.drawRoundRect(r, 14f, 14f, paint);

                paint.setColor(t.accent);
                r.set(17f, 16f, 20.5f, h - 16f);
                c.drawRoundRect(r, 2f, 2f, paint);
            } else if (isPressed()) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(t.fill);
                r.set(10f, 3f, w - 10f, h - 3f);
                c.drawRoundRect(r, 14f, 14f, paint);
            }

            float textX = selected ? 29f : 22f;
            title.setTypeface(selected ? Ui.BOLD : Ui.MEDIUM);
            title.setColor(selected ? t.accent : t.ink);
            c.drawText(fittedName, textX, 27f, title);

            meta.setColor(t.ink2);
            c.drawText(summary, textX, 46f, meta);

            if (selected) {
                float px = w - 22f - pillW;
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Theme.alpha(t.accent, t.night ? 0.25f : 0.14f));
                r.set(px, h / 2f - 12f, px + pillW, h / 2f + 12f);
                c.drawRoundRect(r, 12f, 12f, paint);

                pill.setColor(t.accent);
                pill.setTextAlign(Paint.Align.CENTER);
                Paint.FontMetrics pfm = pill.getFontMetrics();
                c.drawText("SELECTED", px + pillW / 2f, h / 2f - (pfm.ascent + pfm.descent) / 2f, pill);
            }
        }
    }

    private static final class FooterSummary extends View {
        private final TextPaint namePaint = Ui.text(Ui.BOLD, 14.5f), subPaint = Ui.text(Ui.REGULAR, 13f);
        private String name = "", sub = "";

        FooterSummary(Context c, Theme t) {
            super(c);
            namePaint.setColor(t.ink);
            subPaint.setColor(t.ink2);
        }

        void setEntry(RouteEntry e) {
            if (e == null) {
                name = "";
                sub = "";
            } else {
                name = e.name;
                sub = e.summary();
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            if (name.isEmpty()) return;
            float w = Math.max(80f, getWidth());
            c.drawText(Ui.fit(name, namePaint, w), 0f, 32f, namePaint);
            c.drawText(Ui.fit(sub, subPaint, w), 0f, 51f, subPaint);
        }
    }

    private static final class EmptyRow extends View {
        private final TextPaint text = Ui.text(Ui.MEDIUM, 16);
        private final String msg;

        EmptyRow(Context c, Theme t, String msg) {
            super(c);
            this.msg = msg;
            text.setColor(t.ink2);
            text.setTextAlign(Paint.Align.CENTER);
        }

        @Override protected void onDraw(Canvas c) {
            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(msg, getWidth() / 2f, getHeight() / 2f - (fm.ascent + fm.descent) / 2f, text);
        }
    }

    // ---- Live Test Drive HUD Bar ---------------------------------------------------------------

    static final class HudBar extends FrameLayout implements Theme.Themed {
        static final int X = 96, Y = 10, W = 568, H = 70;

        interface Actions {
            void onTogglePause();
            void onCycleSpeed();
            void onNextTurn();
            void onStop();
            void onHide();
        }

        private final CardDrawable card = new CardDrawable(18);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint titlePaint = Ui.text(Ui.BOLD, 14.5f);
        private final TextPaint pctPaint = Ui.text(Ui.BOLD, 13f);
        private final TextPaint badgePaint = Ui.text(Ui.BOLD, 11.5f);
        private final Btn pauseBtn, speedBtn, turnBtn, stopBtn, hideBtn;

        private Theme theme = Theme.DAY;
        private String routeName = "", fittedName = "";
        private float progress;
        private long shown, hidden, wrong;
        private int missingTiles;
        private boolean paused, hasNextTurn = true;

        HudBar(Context c, Actions actions) {
            super(c);
            setWillNotDraw(false);
            setClipChildren(false);
            setClickable(true);
            pctPaint.setFontFeatureSettings("tnum");
            pctPaint.setTextAlign(Paint.Align.RIGHT);
            badgePaint.setFontFeatureSettings("tnum");

            pauseBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_pause, 18).radius(12), 320, 11, 40, 48);
            pauseBtn.setContentDescription("Pause or resume test drive");
            pauseBtn.skin((b, t) -> {
                if (paused) b.colors(t.accentSoft, t.fillActive, t.accent);
                else b.colors(t.fill, t.fillActive, t.ink);
            });
            pauseBtn.setOnClickListener(v -> actions.onTogglePause());

            speedBtn = Ui.place(this, new Btn(c).label("1\u00d7", Ui.text(Ui.BOLD, 14)).radius(12), 364, 11, 46, 48);
            speedBtn.setContentDescription("Playback speed");
            speedBtn.skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink));
            speedBtn.setOnClickListener(v -> actions.onCycleSpeed());

            turnBtn = Ui.place(this, new Btn(c).icon(R.drawable.ic_next, 18).radius(12), 414, 11, 40, 48);
            turnBtn.setContentDescription("Jump to next turn");
            turnBtn.skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink));
            turnBtn.setOnClickListener(v -> actions.onNextTurn());

            stopBtn = Ui.place(this, new Btn(c).label("Stop", Ui.text(Ui.BOLD, 14)).radius(12), 458, 11, 48, 48);
            stopBtn.setContentDescription("Stop test drive");
            stopBtn.skin((b, t) -> b.colors(Theme.alpha(t.red, Theme.lerp(0.14f, 0.24f, t.nightAmount)), t.fillActive, t.red));
            stopBtn.setOnClickListener(v -> actions.onStop());

            hideBtn = Ui.place(this, new Btn(c).label("Hide", Ui.text(Ui.BOLD, 14)).radius(12), 510, 11, 50, 48);
            hideBtn.setContentDescription("Hide test drive bar");
            hideBtn.skin((b, t) -> b.colors(t.fill, t.fillActive, t.ink));
            hideBtn.setOnClickListener(v -> actions.onHide());

            applyTheme(Theme.DAY);
        }

        void start(String name, float speed, int missingTiles, boolean hasNextTurn) {
            this.routeName = name != null ? name : "";
            this.fittedName = Ui.fit(this.routeName, titlePaint, 144f);
            this.progress = 0f;
            this.shown = 0L;
            this.hidden = 0L;
            this.wrong = 0L;
            this.missingTiles = Math.max(0, missingTiles);
            this.paused = false;
            setSpeed(speed);
            setPaused(false);
            setNextTurnEnabled(hasNextTurn);
            invalidate();
        }

        void update(float progress, long shown, long hidden, long wrong, boolean hasNextTurn) {
            this.progress = Ui.clamp(progress, 0f, 1f);
            this.shown = shown;
            this.hidden = hidden;
            this.wrong = wrong;
            setNextTurnEnabled(hasNextTurn);
            invalidate();
        }

        void setSpeed(float speed) {
            speedBtn.label(speedLabel(speed));
        }

        void setPaused(boolean paused) {
            this.paused = paused;
            pauseBtn.iconDrawable(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            pauseBtn.applyTheme(theme);
            invalidate();
        }

        private void setNextTurnEnabled(boolean enabled) {
            if (this.hasNextTurn == enabled) return;
            this.hasNextTurn = enabled;
            turnBtn.setEnabled(enabled);
            turnBtn.setAlpha(enabled ? 1f : 0.35f);
        }

        @Override public void applyTheme(Theme t) {
            theme = t;
            card.theme(t);
            titlePaint.setColor(t.ink);
            pctPaint.setColor(t.ink2);
            invalidate();
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            card.setBounds(0, 0, w, h);
        }

        @Override protected void onDraw(Canvas c) {
            card.draw(c);

            // Top row: route name + slim progress bar + percentage
            c.drawText(fittedName, 14f, 25.5f, titlePaint);

            float barL = 166f, barR = 258f, barT = 18.5f, barB = 23.5f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(theme.fill);
            r.set(barL, barT, barR, barB);
            c.drawRoundRect(r, 2.5f, 2.5f, paint);

            float fillW = (barR - barL) * progress;
            if (fillW > 0.5f) {
                paint.setColor(paused ? theme.ink3 : theme.accent);
                r.set(barL, barT, Math.max(barL + 5f, barL + fillW), barB);
                c.drawRoundRect(r, 2.5f, 2.5f, paint);
            }

            c.drawText(String.format(Locale.US, "%.0f%%", progress * 100f), 306f, 25f, pctPaint);

            // Bottom row: telemetry badges (Shown, Hidden, Wrong, optional Missing)
            float x = 14f;
            x = drawBadge(c, x, 38f, "Shown " + shown, theme.fill, theme.ink2);
            x = drawBadge(c, x, 38f, "Hidden " + hidden, theme.fill, theme.ink2);

            int wrongBg = wrong == 0
                    ? theme.greenSoft
                    : Theme.alpha(theme.red, Theme.lerp(0.16f, 0.28f, theme.nightAmount));
            int wrongFg = wrong == 0 ? theme.green : theme.red;
            x = drawBadge(c, x, 38f, wrong + " wrong", wrongBg, wrongFg);

            if (missingTiles > 0) {
                int warnBg = Theme.alpha(theme.amber, Theme.lerp(0.16f, 0.26f, theme.nightAmount));
                drawBadge(c, x, 38f, missingTiles + " missing", warnBg, theme.amber);
            }

            // Divider before controls
            paint.setColor(theme.hairline);
            c.drawRect(313f, 12f, 314f, 58f, paint);
        }

        private float drawBadge(Canvas c, float x, float y, String label, int bg, int fg) {
            float tw = badgePaint.measureText(label);
            float bw = tw + 14f;
            if (x + bw > 308f) return x;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(x, y, x + bw, y + 22f);
            c.drawRoundRect(r, 7f, 7f, paint);

            badgePaint.setColor(fg);
            badgePaint.setTextAlign(Paint.Align.LEFT);
            Paint.FontMetrics fm = badgePaint.getFontMetrics();
            c.drawText(label, x + 7f, y + 11f - (fm.ascent + fm.descent) / 2f, badgePaint);
            return x + bw + 5f;
        }
    }

    // ---- Test Drive Summary Modal --------------------------------------------------------------

    interface SummaryListener {
        void onReplay();
        void onChooseRoute();
    }

    static Dialog showSummary(Context context, Theme t, String routeName, boolean completed,
                              float progress, long shown, long hidden, long wrong,
                              int missingTiles, SummaryListener listener) {
        final Dialog dialog = new Dialog(context);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        final int cardW = 500, pad = 12, margin = 24;
        final int innerW = cardW - margin * 2;
        final int tileW = (innerW - 10) / 2, tileH = 74;
        final int headerY = 22, headerH = 52;
        final int gridY = headerY + headerH + 16;
        final int footerY = gridY + tileH * 2 + 10 + 14;
        final int actionsY = footerY + 34 + 18;
        final int cardH = actionsY + 48 + 22;

        FrameLayout outer = new FrameLayout(context);
        outer.setPadding(pad, pad, pad, pad);
        outer.setClipChildren(false);
        outer.setClipToPadding(false);

        final CardDrawable cardBg = new CardDrawable(24).theme(t);
        FrameLayout card = new FrameLayout(context) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                cardBg.setBounds(0, 0, w, h);
            }
            @Override protected void onDraw(Canvas c) {
                cardBg.draw(c);
            }
        };
        card.setWillNotDraw(false);
        card.setClipChildren(false);
        outer.addView(card, new FrameLayout.LayoutParams(cardW, cardH));

        SummaryHeader header = new SummaryHeader(context, t,
                completed ? "Test drive complete" : "Test drive stopped",
                routeName, wrong == 0);
        Ui.place(card, header, margin, headerY, innerW, headerH);

        String pct = String.format(Locale.US, "%.0f%%", Ui.clamp(progress, 0f, 1f) * 100f);
        Ui.place(card, new MetricTile(context, t, "COMPLETION", pct, t.ink, false),
                margin, gridY, tileW, tileH);
        Ui.place(card, new MetricTile(context, t, "WALL SHOWN", String.valueOf(shown), t.ink, false),
                margin + tileW + 10, gridY, tileW, tileH);
        Ui.place(card, new MetricTile(context, t, "WALL HIDDEN", String.valueOf(hidden), t.ink, false),
                margin, gridY + tileH + 10, tileW, tileH);
        Ui.place(card, new MetricTile(context, t, "WRONG WALLS", String.valueOf(wrong),
                wrong == 0 ? t.green : t.red, wrong > 0),
                margin + tileW + 10, gridY + tileH + 10, tileW, tileH);

        Ui.place(card, new CacheFooter(context, t, missingTiles), margin, footerY, innerW, 34);

        int btnGap = 10;
        int btnW = (innerW - btnGap * 2) / 3;
        Btn replayBtn = new Btn(context).label("Replay", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        replayBtn.colors(t.fill, t.fillActive, t.ink);
        replayBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onReplay();
        });
        Ui.place(card, replayBtn, margin, actionsY, btnW, 48);

        Btn routesBtn = new Btn(context).label("Routes", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        routesBtn.colors(t.fill, t.fillActive, t.ink);
        routesBtn.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onChooseRoute();
        });
        Ui.place(card, routesBtn, margin + btnW + btnGap, actionsY, btnW, 48);

        Btn doneBtn = new Btn(context).label("Done", Ui.text(Ui.BOLD, 15.5f)).radius(14);
        doneBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
        doneBtn.setOnClickListener(v -> dialog.dismiss());
        Ui.place(card, doneBtn, margin + (btnW + btnGap) * 2, actionsY, innerW - (btnW + btnGap) * 2, 48);

        dialog.setContentView(outer);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawableResource(android.R.color.transparent);
            w.setDimAmount(0.55f);
            w.setLayout(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dialog.show();
        return dialog;
    }

    private static final class SummaryHeader extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint title = Ui.text(Ui.BOLD, 21), sub = Ui.text(Ui.MEDIUM, 14.5f),
                badge = Ui.text(Ui.BOLD, 12.5f, 0.05f);
        private final String titleText, subText, badgeText;
        private final int badgeFill, badgeBorder, badgeFg;
        private final float badgeW;

        SummaryHeader(Context c, Theme t, String titleText, String subText, boolean pass) {
            super(c);
            this.titleText = titleText;
            this.subText = subText != null ? subText : "";
            this.badgeText = pass ? "PASS" : "CHECK";
            title.setColor(t.ink);
            sub.setColor(t.ink2);
            badgeFill = pass ? t.greenSoft : Theme.alpha(t.red, t.night ? 0.24f : 0.14f);
            badgeBorder = pass ? t.greenBorder : Theme.alpha(t.red, 0.45f);
            badgeFg = pass ? t.green : t.red;
            badge.setColor(badgeFg);
            badge.setTextAlign(Paint.Align.CENTER);
            badgeW = Math.max(72f, badge.measureText(badgeText) + 24f);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth();
            float avail = Math.max(120f, w - badgeW - 14f);
            c.drawText(Ui.fit(titleText, title, avail), 0f, 22f, title);
            c.drawText(Ui.fit(subText, sub, avail), 0f, 45f, sub);

            float bx = w - badgeW, by = 6f, bh = 30f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(badgeFill);
            r.set(bx, by, w, by + bh);
            c.drawRoundRect(r, 15f, 15f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(badgeBorder);
            r.set(bx + 0.5f, by + 0.5f, w - 0.5f, by + bh - 0.5f);
            c.drawRoundRect(r, 14.5f, 14.5f, paint);

            Paint.FontMetrics fm = badge.getFontMetrics();
            c.drawText(badgeText, bx + badgeW / 2f, by + bh / 2f - (fm.ascent + fm.descent) / 2f, badge);
        }
    }

    private static final class MetricTile extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint label = Ui.text(Ui.BOLD, 11.5f, 0.05f), value = Ui.text(Ui.BOLD, 24);
        private final String labelText, valueText;
        private final int fill, stroke;

        MetricTile(Context c, Theme t, String labelText, String valueText, int valueColor, boolean alert) {
            super(c);
            this.labelText = labelText;
            this.valueText = valueText;
            label.setColor(t.ink3);
            value.setColor(valueColor);
            value.setFontFeatureSettings("tnum");
            fill = alert ? Theme.alpha(t.red, t.night ? 0.16f : 0.09f) : t.surface2;
            stroke = alert ? Theme.alpha(t.red, 0.40f) : t.hairline;
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(fill);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 16f, 16f, paint);

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1f);
            paint.setColor(stroke);
            r.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(r, 15.5f, 15.5f, paint);

            c.drawText(labelText, 16f, 24f, label);
            c.drawText(valueText, 16f, 56f, value);
        }
    }

    private static final class CacheFooter extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final TextPaint text = Ui.text(Ui.MEDIUM, 13.5f);
        private final String message;
        private final int bg, dotColor, fg;

        CacheFooter(Context c, Theme t, int missingTiles) {
            super(c);
            boolean ok = missingTiles == 0;
            message = ok
                    ? "All route map tiles cached offline"
                    : missingTiles + (missingTiles == 1 ? " route tile missing from cache" : " route tiles missing from cache");
            bg = ok ? t.surface2 : Theme.alpha(t.amber, t.night ? 0.18f : 0.12f);
            dotColor = ok ? t.green : t.amber;
            fg = ok ? t.ink2 : t.amber;
            text.setColor(fg);
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(bg);
            r.set(0, 0, w, h);
            c.drawRoundRect(r, 11f, 11f, paint);

            paint.setColor(dotColor);
            c.drawCircle(16f, h / 2f, 4f, paint);

            Paint.FontMetrics fm = text.getFontMetrics();
            c.drawText(Ui.fit(message, text, Math.max(80f, w - 40f)), 28f, h / 2f - (fm.ascent + fm.descent) / 2f, text);
        }
    }
}
