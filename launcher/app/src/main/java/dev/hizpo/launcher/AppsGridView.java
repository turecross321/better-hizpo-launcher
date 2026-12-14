package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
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

        GridBody(Context c) {
            super(c);
            header = new SectionHeader(c, () -> {
                expanded = !expanded;
                sync();
            });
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
                header.bind(redundantCount, expanded, theme);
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
                        for (int i = 0; i < redundantCount; i++) {
                            Cell cell = pool.get(primaryCount + i);
                            if (cell.getParent() != null) {
                                ((ViewGroup) cell.getParent()).removeView(cell);
                            }
                            addView(cell);
                        }
                    }
                } else if (getChildCount() > tailStart) {
                    removeViews(tailStart, getChildCount() - tailStart);
                }
                requestLayout();
                return;
            }

            removeAllViews();
            int cellIdx = 0;
            for (int i = 0; i < primaryCount; i++) {
                addView(pool.get(cellIdx++));
            }
            if (redundantCount > 0) {
                header.bind(redundantCount, expanded, theme);
                addView(header);
                if (expanded) {
                    for (int i = 0; i < redundantCount; i++) {
                        addView(pool.get(cellIdx++));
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
        private final Path chevronPath = new Path();
        private final RectF rect = new RectF();
        private String title = "";
        private int lastCount = -1;
        private boolean expanded;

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

        void applyTheme(Theme t) {
            bgPaint.setColor(t.surface2);
            borderPaint.setColor(t.hairline);
            labelPaint.setColor(t.ink2);
            chevronPaint.setColor(t.ink3);
            invalidate();
        }

        void bind(int count, boolean expanded, Theme t) {
            if (count != lastCount) {
                lastCount = count;
                this.title = "Replaced apps (" + count + ")";
            }
            this.expanded = expanded;
            applyTheme(t);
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
            chevronPath.rewind();
            if (expanded) {
                chevronPath.moveTo(cx - 5f, cy - 2.5f);
                chevronPath.lineTo(cx, cy + 2.5f);
                chevronPath.lineTo(cx + 5f, cy - 2.5f);
            } else {
                chevronPath.moveTo(cx - 2.5f, cy - 5f);
                chevronPath.lineTo(cx + 2.5f, cy);
                chevronPath.lineTo(cx - 2.5f, cy + 5f);
            }
            c.drawPath(chevronPath, chevronPaint);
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

        void setInk(int ink) {
            label.setColor(ink);
            invalidate();
        }

        void bind(AppCatalog.App a, int ink) {
            label.setColor(ink);
            if (a != app) {
                app = a;
                text = "";
                textWidth = -1;
            }
            invalidate();
        }

        void unbind() {
            app = null;
            text = "";
            textWidth = -1;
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
