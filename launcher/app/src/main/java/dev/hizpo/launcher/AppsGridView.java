package dev.hizpo.launcher;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Handler;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Every app, four to a row, wrapped in {@link BounceScrollView} for smooth fling and rubber-band overscroll. */
final class AppsGridView extends BounceScrollView implements Theme.Themed {
    private static final int COLS = 4;
    private static final int H_GAP = 18;
    private static final int V_GAP = 24;
    private static final int PAD_H = 28;
    private static final int PAD_V = 24;
    private static final int CELL_H = 106;
    private static final int HEADER_H = 44;
    private static final int HEADER_TOP_GAP = 24;
    private static final int HEADER_BOTTOM_GAP = 20;

    private final GridBody grid;
    private final Consumer<AppCatalog.App> launch;
    private List<AppCatalog.App> primaryApps = Collections.emptyList();
    private List<AppCatalog.App> redundantApps = Collections.emptyList();
    private List<AppCatalog.App> lastSourceApps;
    private Theme theme = Theme.DAY;
    private boolean expanded;

    AppsGridView(Context c, Consumer<AppCatalog.App> launch) {
        super(c);
        this.launch = launch;
        setVerticalScrollBarEnabled(false);
        setClipToPadding(false);
        grid = new GridBody(c);
        addView(grid, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        applyTheme(Theme.DAY);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    static final int CULL_MARGIN_PX = 180;

    /**
     * Marks off-screen app cells {@link View#INVISIBLE} (never {@link View#GONE}) based on scroll
     * position so entering Apps only records DisplayLists for visible rows while preserving exact
     * scroll layout (no {@code drawChild} override).
     */
    void updateVisibleCells() {
        if (grid == null || grid.collapsing) return;
        int vh = getHeight();
        if (vh <= 0) vh = 600;
        int sy = getScrollY();
        int ty = Math.round(grid.getTranslationY());
        int top = sy - ty - CULL_MARGIN_PX;
        int bottom = sy - ty + vh + CULL_MARGIN_PX;
        for (int i = 0, n = grid.getChildCount(); i < n; i++) {
            View child = grid.getChildAt(i);
            int ct = child.getTop();
            int cb = child.getBottom();
            if (cb <= ct) continue;
            int vis = (cb > top && ct < bottom) ? VISIBLE : INVISIBLE;
            if (child.getVisibility() != vis) {
                child.setVisibility(vis);
            }
        }
    }

    @Override protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        updateVisibleCells();
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        updateVisibleCells();
    }

    @Override protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (changedView == this && visibility == VISIBLE) {
            updateVisibleCells();
        }
    }

    /**
     * Pre-uploads visible app icon bitmaps to SkiaGL's GPU texture cache in staggered idle batches
     * so Frame 1 of the APPS tab switch never stalls on RenderThread Sync & Upload.
     */
    void prewarmTextures(Handler targetUi, BooleanSupplier alive) {
        prewarmTextures(targetUi, alive, null);
    }

    void prewarmTextures(Handler targetUi, BooleanSupplier alive, BooleanSupplier paused) {
        int limit = Math.min(primaryApps.size(), 24);
        if (limit <= 0) return;
        List<Bitmap> icons = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            Bitmap b = primaryApps.get(i).icon;
            if (b != null && !b.isRecycled()) icons.add(b);
        }
        Ui.prewarmBitmaps(targetUi, icons, 4, 40L, alive, paused);
    }

    /** Returns true for stock/legacy apps made redundant by this launcher and aa-receiver. */
    static boolean isRedundantApp(String pkg, String label) {
        String p = pkg != null ? pkg.trim().toLowerCase(Locale.ROOT) : "";
        if (p.equals("com.nwd.radio")
                || p.equals("com.nwd.android.music.ui")
                || p.equals("com.nwd.android.video.ui")
                || p.equals("com.nwd.auxin")
                || p.equals("com.nwd.dvd")
                || p.equals("com.nwd.can.cd")
                || p.equals("com.nwd.can.setting")
                || p.equals("com.nwd.mycar")
                || p.equals("com.nwd.audioset")
                || p.equals("com.nwd.android.phone")
                || p.equals("com.nwd.bt.music")
                || p.equals("com.nwd.guidebookskin")
                || p.equals("com.android.launcher") || p.startsWith("com.android.launcher.")
                || p.equals("com.android.launchertheme") || p.startsWith("com.android.launchertheme.")
                || p.equals("dev.hizpo.aa")
                || p.equals("com.nwd.bt") || p.startsWith("com.nwd.bt.")
                || p.equals("com.zjinnova") || p.startsWith("com.zjinnova.")
                || p.equals("com.carletter") || p.startsWith("com.carletter.")) {
            return true;
        }
        String l = label != null ? label.trim().toLowerCase(Locale.ROOT) : "";
        return l.contains("car cd")
                || l.contains("zlink")
                || l.contains("z-link")
                || l.equals("sw learning")
                || l.equals("steering wheel")
                || l.equals("tool box")
                || l.equals("toolbox")
                || l.equals("ui style")
                || l.equals("wallpaper")
                || l.equals("my car")
                || l.equals("screen off")
                || l.equals("lock screen")
                || l.equals("reboot");
    }

    void setApps(List<AppCatalog.App> list) {
        if (list != null && list == lastSourceApps) return;
        lastSourceApps = list;
        if (list == null || list.isEmpty()) {
            primaryApps = Collections.emptyList();
            redundantApps = Collections.emptyList();
        } else {
            List<AppCatalog.App> primary = new ArrayList<>();
            List<AppCatalog.App> redundant = new ArrayList<>();
            for (AppCatalog.App app : list) {
                if (app == null) continue;
                if (isRedundantApp(app.pkg, app.label)) {
                    redundant.add(app);
                } else {
                    primary.add(app);
                }
            }
            primaryApps = primary;
            redundantApps = redundant;
        }
        if (redundantApps.isEmpty()) expanded = false;
        grid.sync();
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        setBackgroundColor(t.bg);
        grid.applyTheme(t);
    }

    private final class GridBody extends ViewGroup {
        private final List<Cell> pool = new ArrayList<>();
        private final Consumer<AppCatalog.App> onCellTap = app -> {
            if (app != null) launch.accept(app);
        };
        private final SectionHeader header;
        private boolean collapsing;

        GridBody(Context c) {
            super(c);
            header = new SectionHeader(c, this::toggleSection);
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        private void toggleSection() {
            int first = indexOfChild(header) + 1;
            if (!expanded || !isShown() || first >= getChildCount()) {
                expanded = !expanded;
                sync(true);
                return;
            }
            // Keep the rows measured until the fade and scroll finish. Otherwise
            // ScrollView clamps to the shorter content height in a single frame.
            collapsing = !collapsing;
            header.bind(redundantApps.size(), !collapsing, theme, true);
            if (collapsing) {
                int bottom = Math.max(0, header.getBottom() + PAD_V - AppsGridView.this.getHeight());
                if (AppsGridView.this.getScrollY() > bottom) AppsGridView.this.smoothScrollTo(0, bottom);
            }
            for (int i = first; i < getChildCount(); i++) {
                View cell = getChildAt(i);
                cell.animate().cancel();
                cell.setVisibility(VISIBLE);
                cell.setEnabled(!collapsing);
                cell.animate().alpha(collapsing ? 0f : 1f).translationY(collapsing ? -10f : 0f)
                        .setStartDelay(0).setDuration(250L).setInterpolator(collapsing ? Ui.IN : Ui.OUT)
                        .withEndAction(collapsing && i == first ? this::finishCollapse : null).start();
            }
        }

        private void finishCollapse() {
            if (collapsing) {
                sync(false);
                updateVisibleCells();
            }
        }

        void applyTheme(Theme t) {
            header.applyTheme(t);
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child instanceof Cell) {
                    ((Cell) child).setInk(t.ink);
                }
            }
        }

        private boolean canToggleInPlace(int primaryCount, int redundantCount) {
            if (redundantCount <= 0 || getChildCount() <= primaryCount) return false;
            if (getChildAt(primaryCount) != header) return false;
            for (int i = 0; i < primaryCount; i++) {
                if (getChildAt(i) != pool.get(i)) return false;
            }
            return true;
        }

        void sync() {
            sync(false);
        }

        void sync(boolean animateReveal) {
            if (collapsing) {
                collapsing = false;
                expanded = false;
                for (int i = indexOfChild(header) + 1; i < getChildCount(); i++) {
                    View cell = getChildAt(i);
                    cell.animate().cancel();
                    cell.setEnabled(true);
                }
            }
            int primaryCount = primaryApps.size();
            int redundantCount = redundantApps.size();
            int neededCells = primaryCount + (expanded ? redundantCount : 0);
            while (pool.size() < neededCells) {
                pool.add(new Cell(getContext(), onCellTap));
            }
            for (int i = 0; i < primaryCount; i++) {
                pool.get(i).bind(primaryApps.get(i), theme.ink);
            }
            if (expanded) {
                for (int i = 0; i < redundantCount; i++) {
                    pool.get(primaryCount + i).bind(redundantApps.get(i), theme.ink);
                }
            }
            int keepBound = primaryCount + redundantCount;
            for (int i = Math.max(neededCells, keepBound); i < pool.size(); i++) {
                pool.get(i).unbind();
            }

            if (canToggleInPlace(primaryCount, redundantCount)) {
                header.bind(redundantCount, expanded, theme, animateReveal && isShown());
                int tailStart = primaryCount + 1;
                if (expanded) {
                    int existingTail = getChildCount() - tailStart;
                    boolean tailMatches = existingTail == redundantCount;
                    if (tailMatches) {
                        for (int i = 0; i < redundantCount; i++) {
                            if (getChildAt(tailStart + i) != pool.get(primaryCount + i)) {
                                tailMatches = false;
                                break;
                            }
                        }
                    }
                    if (!tailMatches) {
                        if (existingTail > 0) removeViews(tailStart, existingTail);
                        boolean doAnim = animateReveal && isShown();
                        for (int i = 0; i < redundantCount; i++) {
                            Cell cell = pool.get(primaryCount + i);
                            if (cell.getParent() != null) {
                                ((ViewGroup) cell.getParent()).removeView(cell);
                            }
                            cell.animate().cancel();
                            cell.setVisibility(VISIBLE);
                            addView(cell);
                            if (doAnim) {
                                int row = i / COLS;
                                cell.setAlpha(0f);
                                cell.setTranslationY(12f);
                                cell.animate().alpha(1f).translationY(0f)
                                        .setStartDelay(Math.min(row * 20L, 80L))
                                        .setDuration(220L).setInterpolator(Ui.OUT)
                                        .withEndAction(null).start();
                            } else {
                                cell.setAlpha(1f);
                                cell.setTranslationY(0f);
                            }
                        }
                    }
                } else if (getChildCount() > tailStart) {
                    for (int i = tailStart; i < getChildCount(); i++) {
                        View child = getChildAt(i);
                        child.animate().cancel();
                        child.setAlpha(1f);
                        child.setTranslationY(0f);
                    }
                    removeViews(tailStart, getChildCount() - tailStart);
                }
                requestLayout();
                return;
            }

            removeAllViews();
            int cellIdx = 0;
            for (int i = 0; i < primaryCount; i++) {
                Cell cell = pool.get(cellIdx++);
                cell.animate().cancel();
                cell.setAlpha(1f);
                cell.setTranslationY(0f);
                addView(cell);
            }
            if (redundantCount > 0) {
                header.bind(redundantCount, expanded, theme, false);
                addView(header);
                if (expanded) {
                    for (int i = 0; i < redundantCount; i++) {
                        Cell cell = pool.get(cellIdx++);
                        cell.animate().cancel();
                        cell.setAlpha(1f);
                        cell.setTranslationY(0f);
                        addView(cell);
                    }
                }
            }
            requestLayout();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            int innerW = Math.max(0, w - PAD_H * 2 - H_GAP * (COLS - 1));
            int cellW = innerW / COLS;
            int cwSpec = MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY);
            int chSpec = MeasureSpec.makeMeasureSpec(CELL_H, MeasureSpec.EXACTLY);

            int childCount = getChildCount();
            int primaryCount = primaryApps.size();
            int primaryRows = (primaryCount + COLS - 1) / COLS;
            int childIdx = 0;
            for (int i = 0; i < primaryCount && childIdx < childCount; i++) {
                getChildAt(childIdx++).measure(cwSpec, chSpec);
            }
            int y = PAD_V;
            if (primaryRows > 0) {
                y += primaryRows * CELL_H + (primaryRows - 1) * V_GAP;
            }

            int redundantCount = redundantApps.size();
            if (redundantCount > 0 && childIdx < childCount) {
                if (primaryRows > 0) y += HEADER_TOP_GAP;
                int hwSpec = MeasureSpec.makeMeasureSpec(Math.max(0, w - PAD_H * 2), MeasureSpec.EXACTLY);
                int hhSpec = MeasureSpec.makeMeasureSpec(HEADER_H, MeasureSpec.EXACTLY);
                getChildAt(childIdx++).measure(hwSpec, hhSpec);
                y += HEADER_H;
                if (expanded) {
                    int redundantRows = (redundantCount + COLS - 1) / COLS;
                    for (int i = 0; i < redundantCount && childIdx < childCount; i++) {
                        getChildAt(childIdx++).measure(cwSpec, chSpec);
                    }
                    if (redundantRows > 0) {
                        y += HEADER_BOTTOM_GAP + redundantRows * CELL_H + (redundantRows - 1) * V_GAP;
                    }
                }
            }

            setMeasuredDimension(w, y + PAD_V);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int innerW = Math.max(0, w - PAD_H * 2 - H_GAP * (COLS - 1));
            int cellW = innerW / COLS;
            int y = PAD_V;
            int childIdx = 0;
            int childCount = getChildCount();

            int primaryCount = primaryApps.size();
            int primaryRows = (primaryCount + COLS - 1) / COLS;
            for (int i = 0; i < primaryCount && childIdx < childCount; i++) {
                int col = i % COLS;
                int row = i / COLS;
                int x = PAD_H + col * (cellW + H_GAP);
                int cy = y + row * (CELL_H + V_GAP);
                getChildAt(childIdx++).layout(x, cy, x + cellW, cy + CELL_H);
            }
            if (primaryRows > 0) {
                y += primaryRows * CELL_H + (primaryRows - 1) * V_GAP;
            }

            int redundantCount = redundantApps.size();
            if (redundantCount > 0 && childIdx < childCount) {
                if (primaryRows > 0) y += HEADER_TOP_GAP;
                getChildAt(childIdx++).layout(PAD_H, y, Math.max(PAD_H, w - PAD_H), y + HEADER_H);
                y += HEADER_H;
                if (expanded) {
                    y += HEADER_BOTTOM_GAP;
                    for (int i = 0; i < redundantCount && childIdx < childCount; i++) {
                        int col = i % COLS;
                        int row = i / COLS;
                        int x = PAD_H + col * (cellW + H_GAP);
                        int cy = y + row * (CELL_H + V_GAP);
                        getChildAt(childIdx++).layout(x, cy, x + cellW, cy + CELL_H);
                    }
                }
            }
        }
    }

    private static final class SectionHeader extends View {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint labelPaint = Ui.text(Ui.MEDIUM, 14f);
        private final Paint chevronPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private String title = "";
        private int lastCount = -1;
        private boolean expanded;
        private float chevronDeg;
        private ValueAnimator chevronAnim;

        SectionHeader(Context c, Runnable onToggle) {
            super(c);
            bgPaint.setStyle(Paint.Style.FILL);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(1f);
            chevronPaint.setStyle(Paint.Style.STROKE);
            chevronPaint.setStrokeWidth(2f);
            chevronPaint.setStrokeCap(Paint.Cap.ROUND);
            chevronPaint.setStrokeJoin(Paint.Join.ROUND);
            Ui.press(this);
            setOnClickListener(v -> onToggle.run());
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void applyTheme(Theme t) {
            bgPaint.setColor(t.surface2);
            borderPaint.setColor(t.hairline);
            labelPaint.setColor(t.ink2);
            chevronPaint.setColor(t.ink3);
            invalidate();
        }

        void bind(int count, boolean expanded, Theme t, boolean animate) {
            if (count != lastCount) {
                lastCount = count;
                this.title = "Replaced apps (" + count + ")";
            }
            boolean changed = this.expanded != expanded;
            this.expanded = expanded;
            float targetDeg = expanded ? 90f : 0f;
            if (changed) {
                if (chevronAnim != null) chevronAnim.cancel();
                if (animate && isShown()) {
                    chevronAnim = ValueAnimator.ofFloat(chevronDeg, targetDeg);
                    chevronAnim.setDuration(220L);
                    chevronAnim.setInterpolator(Ui.OUT);
                    chevronAnim.addUpdateListener(a -> {
                        chevronDeg = (float) a.getAnimatedValue();
                        invalidate();
                    });
                    chevronAnim.start();
                } else {
                    chevronDeg = targetDeg;
                }
            }
            applyTheme(t);
        }

        @Override protected void onDetachedFromWindow() {
            if (chevronAnim != null) chevronAnim.cancel();
            super.onDetachedFromWindow();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            rect.set(0.5f, 0.5f, w - 0.5f, h - 0.5f);
            c.drawRoundRect(rect, 14f, 14f, bgPaint);
            c.drawRoundRect(rect, 14f, 14f, borderPaint);

            float textY = h / 2f - (labelPaint.descent() + labelPaint.ascent()) / 2f;
            c.drawText(title, 18f, textY, labelPaint);

            float cx = w - 22f;
            float cy = h / 2f;
            c.save();
            c.rotate(chevronDeg, cx, cy);
            c.drawLine(cx - 2.5f, cy - 5f, cx + 2.5f, cy, chevronPaint);
            c.drawLine(cx + 2.5f, cy, cx - 2.5f, cy + 5f, chevronPaint);
            c.restore();
        }
    }

    private static final class Cell extends View {
        private final TextPaint label = Ui.text(Ui.MEDIUM, 14.5f);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private AppCatalog.App app;
        private String text = "";
        private int textWidth = -1;

        Cell(Context c, Consumer<AppCatalog.App> onTap) {
            super(c);
            label.setTextAlign(Paint.Align.CENTER);
            Ui.press(this);
            setOnClickListener(v -> onTap.accept(app));
        }

        @Override public boolean hasOverlappingRendering() {
            return false;
        }

        void setInk(int ink) {
            label.setColor(ink);
            invalidate();
        }

        void bind(AppCatalog.App a, int ink) {
            label.setColor(ink);
            if (a != app) {
                app = a;
                int w = getWidth();
                if (app != null && w > 0) {
                    textWidth = w;
                    text = Ui.fit(app.label, label, w);
                } else {
                    text = "";
                    textWidth = -1;
                }
            }
            invalidate();
        }

        void unbind() {
            app = null;
            text = "";
            textWidth = -1;
        }

        @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
            if (app != null && w > 0 && textWidth != w) {
                textWidth = w;
                text = Ui.fit(app.label, label, w);
            }
        }

        @Override protected void onDraw(Canvas c) {
            if (app == null) return;
            int w = getWidth();
            if (textWidth != w) {
                textWidth = w;
                text = Ui.fit(app.label, label, w);
            }
            if (app.icon != null && !app.icon.isRecycled()) {
                c.drawBitmap(app.icon, (w - AppCatalog.ICON) / 2f, 0, paint);
            }
            c.drawText(text, w / 2f, 98, label);
        }
    }
}
