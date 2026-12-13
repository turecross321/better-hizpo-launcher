package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.TextPaint;
import android.view.View;
import android.view.ViewGroup;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/** Every app, four to a row, wrapped in {@link BounceScrollView} for smooth fling and rubber-band overscroll. */
final class AppsGridView extends BounceScrollView implements Theme.Themed {
    private static final int COLS = 4;
    private static final int H_GAP = 18;
    private static final int V_GAP = 24;
    private static final int PAD_H = 28;
    private static final int PAD_V = 24;
    private static final int CELL_H = 106;

    private final GridBody grid;
    private final Consumer<AppCatalog.App> launch;
    private List<AppCatalog.App> apps = Collections.emptyList();
    private int ink = Theme.DAY.ink;

    AppsGridView(Context c, Consumer<AppCatalog.App> launch) {
        super(c);
        this.launch = launch;
        setVerticalScrollBarEnabled(false);
        setClipToPadding(false);
        grid = new GridBody(c);
        addView(grid, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        applyTheme(Theme.DAY);
    }

    void setApps(List<AppCatalog.App> list) {
        apps = list != null ? list : Collections.emptyList();
        grid.sync();
    }

    @Override public void applyTheme(Theme t) {
        setBackgroundColor(t.bg);
        ink = t.ink;
        for (int i = 0; i < grid.getChildCount(); i++) {
            ((Cell) grid.getChildAt(i)).setInk(ink);
        }
    }

    private final class GridBody extends ViewGroup {
        private final List<Cell> pool = new ArrayList<>();

        GridBody(Context c) {
            super(c);
        }

        void sync() {
            int n = apps.size();
            while (pool.size() < n) {
                Cell cell = new Cell(getContext(), app -> {
                    if (app != null) launch.accept(app);
                });
                pool.add(cell);
            }
            int cur = getChildCount();
            if (cur > n) removeViews(n, cur - n);
            for (int i = 0; i < n; i++) {
                Cell cell = pool.get(i);
                cell.bind(apps.get(i), ink);
                if (cell.getParent() == null) addView(cell);
            }
            requestLayout();
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int w = MeasureSpec.getSize(widthSpec);
            int innerW = Math.max(0, w - PAD_H * 2 - H_GAP * (COLS - 1));
            int cellW = innerW / COLS;
            int cwSpec = MeasureSpec.makeMeasureSpec(cellW, MeasureSpec.EXACTLY);
            int chSpec = MeasureSpec.makeMeasureSpec(CELL_H, MeasureSpec.EXACTLY);
            int n = getChildCount();
            for (int i = 0; i < n; i++) {
                getChildAt(i).measure(cwSpec, chSpec);
            }
            int rows = (n + COLS - 1) / COLS;
            int totalH = PAD_V * 2 + (rows > 0 ? rows * CELL_H + (rows - 1) * V_GAP : 0);
            setMeasuredDimension(w, totalH);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int innerW = Math.max(0, w - PAD_H * 2 - H_GAP * (COLS - 1));
            int cellW = innerW / COLS;
            int n = getChildCount();
            for (int i = 0; i < n; i++) {
                int col = i % COLS;
                int row = i / COLS;
                int x = PAD_H + col * (cellW + H_GAP);
                int y = PAD_V + row * (CELL_H + V_GAP);
                getChildAt(i).layout(x, y, x + cellW, y + CELL_H);
            }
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

        @Override protected void onDraw(Canvas c) {
            if (app == null) return;
            int w = getWidth();
            if (textWidth != w) {
                textWidth = w;
                text = Ui.fit(app.label, label, w);
            }
            c.drawBitmap(app.icon, (w - AppCatalog.ICON) / 2f, 0, paint);
            c.drawText(text, w / 2f, 98, label);
        }
    }
}
