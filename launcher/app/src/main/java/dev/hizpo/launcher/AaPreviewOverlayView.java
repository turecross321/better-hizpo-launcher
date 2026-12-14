package dev.hizpo.launcher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import java.util.Locale;

/**
 * Fullscreen 1024x600 two-column modal for tuning Android Auto display scale (120-320 dpi),
 * app dock side, resolution, and frame rate with a live dp-proportional Coolwalk mockup.
 */
final class AaPreviewOverlayView extends FrameLayout implements Theme.Themed {
    interface Listener {
        void onChanged(int density, boolean dockRight, int res, int fps);
        void onClose();
    }

    private static final int MIN_DPI = 120;
    private static final int MAX_DPI = 320;
    private static final int DEFAULT_DPI = 220;
    private static final float RAIL_THRESHOLD_DP = 1024f;

    private final Listener listener;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = Ui.text(Ui.BOLD, 20f, -0.01f);
    private final TextPaint secPaint = Ui.text(Ui.BOLD, 14.5f);
    private final TextPaint dpiValPaint = Ui.text(Ui.BOLD, 16f);
    private final TextPaint hintRightPaint = Ui.text(Ui.MEDIUM, 12f);
    private final TextPaint capLeftPaint = Ui.text(Ui.MEDIUM, 11.5f);
    private final TextPaint capRightPaint = Ui.text(Ui.MEDIUM, 11.5f);
    private final TextPaint pillPaint = Ui.text(Ui.BOLD, 12f, 0.04f);
    private final TextPaint metricPaint = Ui.text(Ui.BOLD, 14f);
    private final TextPaint helperPaint = Ui.text(Ui.MEDIUM, 13f);

    private final RectF sheetBounds = new RectF(24f, 24f, 1000f, 576f);
    private final RectF bezelRect = new RectF(20f, 80f, 612f, 426f);
    private final RectF vpRect = new RectF(30f, 90f, 602f, 416f);
    private final Path vpClip = new Path();
    private final RectF contentRect = new RectF();
    private final RectF dockRect = new RectF();
    private final RectF mapRect = new RectF();
    private final Path mapClip = new Path();
    private final RectF sideColRect = new RectF();
    private final RectF mediaRect = new RectF();
    private final RectF quickRect = new RectF();
    private final RectF turnPillRect = new RectF();
    private final RectF artRect = new RectF();
    private final RectF pillRect = new RectF();
    private final RectF tmpRect = new RectF();

    private final FrameLayout sheet;
    private final CardDrawable sheetBg = new CardDrawable(24);
    private final CardDrawable telemetryBg = new CardDrawable(16);
    private final FrameLayout controlsCard;
    private final CardDrawable controlsBg = new CardDrawable(18);

    private final Btn backBtn, resetBtn, doneBtn;
    private final DpiSlider dpiSlider;
    private final Btn minusBtn, defaultDpiBtn, plusBtn;
    private final SettingsSheetView.SegmentBar dockSeg, resSeg, fpsSeg;

    private Theme t = Theme.DAY;
    private int density = DEFAULT_DPI;
    private boolean dockRight = false;
    private int res = 2;
    private int fps = 1;
    private boolean open;
    private boolean downOutsideSheet;

    private String cachedMetric = "";
    private String cachedHelper = "";
    private String cachedDockHint = "LHD \u00b7 Left";
    private String cachedResHint = "1280 \u00d7 720";
    private String cachedFpsHint = "Smooth";
    private String cachedDpiText = "220 dpi";

    AaPreviewOverlayView(Context c, Listener listener) {
        super(c);
        this.listener = listener;
        setWillNotDraw(false);
        setClickable(true);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setClipChildren(false);

        dpiValPaint.setTextAlign(Paint.Align.RIGHT);
        hintRightPaint.setTextAlign(Paint.Align.RIGHT);
        capRightPaint.setTextAlign(Paint.Align.RIGHT);
        metricPaint.setTextAlign(Paint.Align.RIGHT);

        vpClip.addRoundRect(vpRect, 12f, 12f, Path.Direction.CW);
        telemetryBg.noShadow();
        controlsBg.noShadow();

        sheet = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                sheetBg.setBounds(0, 0, w, h);
                telemetryBg.setBounds(20, 440, 612, 532);
            }

            @Override protected void onDraw(Canvas canvas) {
                sheetBg.draw(canvas);
                drawSheetContent(canvas);
            }
        };
        sheet.setWillNotDraw(false);
        sheet.setClickable(true);
        sheet.setClipChildren(true);
        Ui.place(this, sheet, 24, 24, 976, 552);

        backBtn = Ui.place(sheet, new Btn(c).icon(R.drawable.ic_chevron_left, 20), 16, 11, 42, 42);
        backBtn.radius(14);
        backBtn.setContentDescription("Close");
        backBtn.setOnClickListener(v -> closePressed());

        resetBtn = Ui.place(sheet, new Btn(c).label("Reset", Ui.text(Ui.BOLD, 14.5f)), 758, 11, 86, 42);
        resetBtn.radius(14);
        resetBtn.setOnClickListener(v -> resetDefaults());

        doneBtn = Ui.place(sheet, new Btn(c).label("Done", Ui.text(Ui.BOLD, 15.5f)), 854, 11, 106, 42);
        doneBtn.radius(14);
        doneBtn.setOnClickListener(v -> closePressed());

        controlsCard = new FrameLayout(c) {
            @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
                controlsBg.setBounds(0, 0, w, h);
            }

            @Override protected void onDraw(Canvas canvas) {
                controlsBg.draw(canvas);
                drawControlsLabels(canvas);
            }
        };
        controlsCard.setWillNotDraw(false);
        controlsCard.setClickable(true);
        Ui.place(sheet, controlsCard, 630, 80, 326, 452);

        dpiSlider = Ui.place(controlsCard, new DpiSlider(c), 16, 42, 294, 44);

        minusBtn = Ui.place(controlsCard, new Btn(c).label("\u2212 5", Ui.text(Ui.BOLD, 14.5f)), 16, 110, 88, 38);
        minusBtn.radius(12);
        minusBtn.setOnClickListener(v -> {
            int base = dpiSlider.targetOrCurrentDensity();
            int next = Math.max(MIN_DPI, base - 5);
            if (next != base || next != density) {
                dpiSlider.glideToDensity(next, true);
            }
        });

        defaultDpiBtn = Ui.place(controlsCard, new Btn(c).label("Default", Ui.text(Ui.BOLD, 14f)), 112, 110, 102, 38);
        defaultDpiBtn.radius(12);
        defaultDpiBtn.setOnClickListener(v -> {
            if (dpiSlider.targetOrCurrentDensity() != DEFAULT_DPI || density != DEFAULT_DPI) {
                dpiSlider.glideToDensity(DEFAULT_DPI, true);
            }
        });

        plusBtn = Ui.place(controlsCard, new Btn(c).label("+ 5", Ui.text(Ui.BOLD, 14.5f)), 222, 110, 88, 38);
        plusBtn.radius(12);
        plusBtn.setOnClickListener(v -> {
            int base = dpiSlider.targetOrCurrentDensity();
            int next = Math.min(MAX_DPI, base + 5);
            if (next != base || next != density) {
                dpiSlider.glideToDensity(next, true);
            }
        });

        dockSeg = Ui.place(controlsCard, new SettingsSheetView.SegmentBar(c, new String[]{"Left", "Right"}, idx -> {
            boolean next = idx == 1;
            if (dockRight != next) {
                dockRight = next;
                updateCachedStrings();
                controlsCard.invalidate();
                sheet.invalidate();
                emit();
            }
        }), 16, 202, 294, 42);

        resSeg = Ui.place(controlsCard, new SettingsSheetView.SegmentBar(c, new String[]{"480p", "720p", "1080p"}, idx -> {
            int next = idx + 1;
            if (res != next) {
                res = next;
                updateCachedStrings();
                dpiSlider.invalidate();
                controlsCard.invalidate();
                sheet.invalidate();
                emit();
            }
        }), 16, 298, 294, 42);

        fpsSeg = Ui.place(controlsCard, new SettingsSheetView.SegmentBar(c, new String[]{"60 fps", "30 fps"}, idx -> {
            int next = idx == 1 ? 2 : 1;
            if (fps != next) {
                fps = next;
                updateCachedStrings();
                controlsCard.invalidate();
                sheet.invalidate();
                emit();
            }
        }), 16, 394, 294, 42);

        applyTheme(Theme.DAY);
        syncControls(true, true);
    }

    void setOpenState(boolean isOpen) {
        // The host decides whether to reconnect immediately after closing.
        // Commit a tap still in flight before it reads the changed flag.
        if (open && !isOpen) dpiSlider.finishSelection();
        this.open = isOpen;
    }

    boolean isOpen() {
        return open;
    }

    void bind(int density, boolean dockRight, int res, int fps) {
        this.density = Math.max(MIN_DPI, Math.min(MAX_DPI, density));
        this.dockRight = dockRight;
        this.res = (res >= 1 && res <= 3) ? res : 2;
        this.fps = (fps == 2) ? 2 : 1;
        syncControls(true, true);
    }

    private void resetDefaults() {
        dockRight = false;
        res = 2;
        fps = 1;
        dockSeg.select(0);
        resSeg.select(1);
        fpsSeg.select(0);
        dpiSlider.glideToDensity(DEFAULT_DPI, true);
    }

    private void closePressed() {
        if (listener != null) listener.onClose();
    }

    private void emit() {
        if (listener != null) listener.onChanged(density, dockRight, res, fps);
    }

    private void syncControls(boolean updateSegments, boolean immediate) {
        updateCachedStrings();
        if (updateSegments) {
            dockSeg.select(dockRight ? 1 : 0);
            resSeg.select(res - 1);
            fpsSeg.select(fps == 2 ? 1 : 0);
        }
        dpiSlider.syncToDensity(immediate);
        controlsCard.invalidate();
        sheet.invalidate();
    }

    private void updateCachedStrings() {
        int wPx = resWidthPx();
        int hPx = resHeightPx();
        int wDp = Math.round(wPx * 160f / density);
        int hDp = Math.round(hPx * 160f / density);
        boolean sideDock = wDp >= RAIL_THRESHOLD_DP;
        int railMaxDpi = (wPx * 160) / 1024;

        cachedDpiText = density + " dpi";
        cachedDockHint = dockRight ? "RHD \u00b7 Right" : "LHD \u00b7 Left";
        cachedResHint = wPx + " \u00d7 " + hPx;
        cachedFpsHint = fps == 2 ? "Lower load" : "Smooth";
        cachedMetric = String.format(Locale.US, "%d \u00d7 %d dp  \u00b7  %d\u00d7%d  \u00b7  %d fps",
                wDp, hDp, wPx, hPx, fps == 2 ? 30 : 60);
        String rawHelper = sideDock
                ? "Coolwalk side-rail layout (\u2265 1024 dp). Reconnect Android Auto to apply."
                : "Bottom-dock layout (< 1024 dp). Use \u2264 " + railMaxDpi + " dpi for side rail.";
        cachedHelper = Ui.fit(rawHelper, helperPaint, 562f);

        boolean dirty = density != DEFAULT_DPI || dockRight || res != 2 || fps != 1;
        resetBtn.setEnabled(dirty);
        resetBtn.setAlpha(dirty ? 1f : 0.38f);
    }

    private int resWidthPx() {
        return res == 1 ? 800 : (res == 3 ? 1920 : 1280);
    }

    private int resHeightPx() {
        return res == 1 ? 480 : (res == 3 ? 1080 : 720);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override public void applyTheme(Theme theme) {
        t = theme;
        sheetBg.theme(t).fill(t.bg);
        telemetryBg.theme(t).fill(t.surface);
        controlsBg.theme(t).fill(t.surface);
        titlePaint.setColor(t.ink);
        secPaint.setColor(t.ink);
        dpiValPaint.setColor(t.accent);
        hintRightPaint.setColor(t.ink2);
        capLeftPaint.setColor(t.ink3);
        capRightPaint.setColor(t.ink3);
        metricPaint.setColor(t.ink);
        helperPaint.setColor(t.ink2);

        backBtn.colors(t.fill, t.fillActive, t.ink);
        resetBtn.colors(t.fill, t.fillActive, t.ink2);
        doneBtn.colors(t.accent, Theme.over(0x33000000, t.accent), 0xFFFFFFFF);
        minusBtn.colors(t.fill, t.fillActive, t.ink);
        defaultDpiBtn.colors(t.fill, t.fillActive, t.ink2);
        plusBtn.colors(t.fill, t.fillActive, t.ink);
        dockSeg.applyTheme(t);
        resSeg.applyTheme(t);
        fpsSeg.applyTheme(t);
        dpiSlider.invalidate();
        controlsCard.invalidate();
        sheet.invalidate();
        invalidate();
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        float x = ev.getX();
        float y = ev.getY();
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downOutsideSheet = !sheetBounds.contains(x, y) && !dpiSlider.dragging;
                return true;
            case MotionEvent.ACTION_UP:
                if (downOutsideSheet && !sheetBounds.contains(x, y) && !dpiSlider.dragging) {
                    downOutsideSheet = false;
                    closePressed();
                    return true;
                }
                downOutsideSheet = false;
                return true;
            case MotionEvent.ACTION_CANCEL:
                downOutsideSheet = false;
                return true;
            default:
                return super.onTouchEvent(ev);
        }
    }

    @Override protected void onDraw(Canvas c) {
        // 100% opaque backdrop so launcher text never bleeds through
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(t.night ? 0xFF06070A : 0xFFE4E5EC);
        c.drawRect(0f, 0f, getWidth(), getHeight(), paint);
    }

    private void drawSheetContent(Canvas c) {
        // Header title & divider
        c.drawText("Android Auto Display", 70f, 39f, titlePaint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(t.hairline);
        c.drawRect(0f, 64f, 976f, 65f, paint);

        // Outer preview bezel
        paint.setColor(0xFF0C1017);
        c.drawRoundRect(bezelRect, 20f, 20f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f);
        paint.setColor(t.night ? 0x26FFFFFF : 0x24000000);
        c.drawRoundRect(bezelRect, 20f, 20f, paint);
        paint.setStyle(Paint.Style.FILL);

        // Inner AA viewport clipped
        c.save();
        c.clipPath(vpClip);
        paint.setColor(0xFF0E131B);
        c.drawRect(vpRect, paint);

        float vpW = vpRect.width();
        float vpH = vpRect.height();
        float wDp = resWidthPx() * 160f / density;
        float hDp = resHeightPx() * 160f / density;
        boolean sideDock = wDp >= RAIL_THRESHOLD_DP;
        float dpToPx = clamp(Math.min(vpW / wDp, vpH / hDp), 0.30f, 1.05f);
        float gap = clamp(12f * dpToPx, 5f, 12f);

        contentRect.set(vpRect.left + gap, vpRect.top + gap, vpRect.right - gap, vpRect.bottom - gap);

        // Dock geometry
        if (sideDock) {
            float dockW = clamp(84f * dpToPx, 32f, 70f);
            if (dockRight) {
                dockRect.set(contentRect.right - dockW, contentRect.top, contentRect.right, contentRect.bottom);
                contentRect.right = dockRect.left - gap;
            } else {
                dockRect.set(contentRect.left, contentRect.top, contentRect.left + dockW, contentRect.bottom);
                contentRect.left = dockRect.right + gap;
            }
        } else {
            float dockH = clamp(70f * dpToPx, 28f, 62f);
            dockRect.set(contentRect.left, contentRect.bottom - dockH, contentRect.right, contentRect.bottom);
            contentRect.bottom = dockRect.top - gap;
        }

        float dockRadius = clamp(16f * dpToPx, 7f, 14f);
        paint.setColor(0xFF1A2230);
        c.drawRoundRect(dockRect, dockRadius, dockRadius, paint);

        if (sideDock) {
            // Top status cluster (clock bar + signal dot)
            float clkW = dockRect.width() * 0.56f;
            float clkH = clamp(8f * dpToPx, 4f, 7f);
            tmpRect.set(dockRect.centerX() - clkW / 2f, dockRect.top + 10f,
                    dockRect.centerX() + clkW / 2f, dockRect.top + 10f + clkH);
            paint.setColor(0xFF94A3B8);
            c.drawRoundRect(tmpRect, clkH / 2f, clkH / 2f, paint);
            c.drawCircle(dockRect.centerX(), tmpRect.bottom + 6f, 2.2f, paint);

            // Bottom App Drawer 3x3 dot grid
            float drawerCy = dockRect.bottom - clamp(24f * dpToPx, 14f, 24f);
            drawDrawerDots(c, dockRect.centerX(), drawerCy, clamp(4.2f * dpToPx, 2.2f, 4.2f));
            float drawerTop = drawerCy - clamp(12f * dpToPx, 8f, 14f);

            // Middle 4 app icon circles
            float iconR = clamp(19f * dpToPx, 6.5f, 15f);
            float startY = tmpRect.bottom + 18f + iconR;
            for (int i = 0; i < 4; i++) {
                float cy = startY + i * (iconR * 2.55f);
                if (cy + iconR > drawerTop - 6f) break;
                paint.setColor(i == 0 ? 0xFF4285F4 : (i == 1 ? 0xFF1DB954 : (i == 2 ? 0xFF34A853 : 0xFF64748B)));
                c.drawCircle(dockRect.centerX(), cy, iconR, paint);
            }
        } else {
            // Bottom dock mirrors with dockRight
            float edgePad = clamp(24f * dpToPx, 14f, 24f);
            float drawerCx = dockRight ? dockRect.right - edgePad : dockRect.left + edgePad;
            drawDrawerDots(c, drawerCx, dockRect.centerY(), clamp(4.2f * dpToPx, 2.2f, 4.2f));

            float clkW = clamp(54f * dpToPx, 26f, 52f);
            float clkH = clamp(12f * dpToPx, 6f, 11f);
            float clkCx = dockRight ? dockRect.left + 14f + clkW / 2f : dockRect.right - 14f - clkW / 2f;
            tmpRect.set(clkCx - clkW / 2f, dockRect.centerY() - clkH / 2f,
                    clkCx + clkW / 2f, dockRect.centerY() + clkH / 2f);
            paint.setColor(0xFF94A3B8);
            c.drawRoundRect(tmpRect, clkH / 2f, clkH / 2f, paint);

            float iconR = clamp(18f * dpToPx, 6.5f, 15f);
            float step = iconR * 2.75f;
            for (int i = 0; i < 4; i++) {
                float cx = dockRight
                        ? (drawerCx - 24f - iconR - i * step)
                        : (drawerCx + 24f + iconR + i * step);
                if (dockRight && cx - iconR < tmpRect.right + 10f) break;
                if (!dockRight && cx + iconR > tmpRect.left - 10f) break;
                paint.setColor(i == 0 ? 0xFF4285F4 : (i == 1 ? 0xFF1DB954 : (i == 2 ? 0xFF34A853 : 0xFF64748B)));
                c.drawCircle(cx, dockRect.centerY(), iconR, paint);
            }
        }

        // Coolwalk Split Cards
        float mapW = (contentRect.width() - gap) * 0.63f;
        if (dockRight) {
            sideColRect.set(contentRect.left, contentRect.top, contentRect.right - mapW - gap, contentRect.bottom);
            mapRect.set(sideColRect.right + gap, contentRect.top, contentRect.right, contentRect.bottom);
        } else {
            mapRect.set(contentRect.left, contentRect.top, contentRect.left + mapW, contentRect.bottom);
            sideColRect.set(mapRect.right + gap, contentRect.top, contentRect.right, contentRect.bottom);
        }

        // Map Card
        paint.setColor(0xFF1A2538);
        c.drawRoundRect(mapRect, 12f, 12f, paint);
        mapClip.rewind();
        mapClip.addRoundRect(mapRect, 12f, 12f, Path.Direction.CW);
        c.save();
        c.clipPath(mapClip);

        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(0xFF26354D);
        paint.setStrokeWidth(clamp(6f * dpToPx, 3f, 7f));
        c.drawLine(mapRect.left - 10f, mapRect.centerY() + 30f, mapRect.right + 10f, mapRect.centerY() - 35f, paint);
        c.drawLine(mapRect.left + mapRect.width() * 0.35f, mapRect.top - 10f,
                mapRect.left + mapRect.width() * 0.68f, mapRect.bottom + 10f, paint);

        paint.setColor(0xFF3B82F6);
        paint.setStrokeWidth(clamp(7f * dpToPx, 3.5f, 8f));
        float routeX = mapRect.centerX() - 6f;
        c.drawLine(routeX, mapRect.bottom - 14f, routeX, mapRect.centerY() + 8f, paint);
        c.drawLine(routeX, mapRect.centerY() + 8f, mapRect.right - 28f, mapRect.top + 38f, paint);

        paint.setStyle(Paint.Style.FILL);
        float puckR = clamp(9f * dpToPx, 4.5f, 9f);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(routeX, mapRect.bottom - clamp(34f * dpToPx, 18f, 34f), puckR, paint);
        paint.setColor(0xFF3B82F6);
        c.drawCircle(routeX, mapRect.bottom - clamp(34f * dpToPx, 18f, 34f), puckR * 0.58f, paint);

        float cardPad = clamp(12f * dpToPx, 6f, 12f);
        float navPillW = Math.min(196f * dpToPx, mapRect.width() - 2f * cardPad);
        float navPillH = Math.min(54f * dpToPx, mapRect.height() * 0.28f);
        turnPillRect.set(mapRect.left + cardPad, mapRect.top + cardPad,
                mapRect.left + cardPad + navPillW, mapRect.top + cardPad + navPillH);
        paint.setColor(0xFF0F766E);
        c.drawRoundRect(turnPillRect, 10f, 10f, paint);
        if (navPillW > 46f && navPillH > 20f) {
            paint.setColor(0xFFFFFFFF);
            float stub = clamp(12f * dpToPx, 5f, 12f);
            tmpRect.set(turnPillRect.left + 10f, turnPillRect.centerY() - stub / 2f,
                    turnPillRect.left + 10f + stub, turnPillRect.centerY() + stub / 2f);
            c.drawRoundRect(tmpRect, 3f, 3f, paint);
            float barL = tmpRect.right + 8f;
            float barR = turnPillRect.right - 10f;
            if (barR - barL > 14f) {
                tmpRect.set(barL, turnPillRect.centerY() - 6f, barL + (barR - barL) * 0.78f, turnPillRect.centerY() - 1f);
                c.drawRoundRect(tmpRect, 2.5f, 2.5f, paint);
                paint.setColor(0x99FFFFFF);
                tmpRect.set(barL, turnPillRect.centerY() + 3f, barL + (barR - barL) * 0.52f, turnPillRect.centerY() + 7f);
                c.drawRoundRect(tmpRect, 2f, 2f, paint);
            }
        }
        c.restore();

        // Side Column: Media Card (60%) + Quick Card (40%)
        float mediaH = (sideColRect.height() - gap) * 0.60f;
        mediaRect.set(sideColRect.left, sideColRect.top, sideColRect.right, sideColRect.top + mediaH);
        quickRect.set(sideColRect.left, mediaRect.bottom + gap, sideColRect.right, sideColRect.bottom);

        paint.setColor(0xFF18202E);
        c.drawRoundRect(mediaRect, 12f, 12f, paint);
        float artSize = clamp(48f * dpToPx, 16f, mediaRect.height() * 0.44f);
        artRect.set(mediaRect.left + cardPad, mediaRect.top + cardPad,
                mediaRect.left + cardPad + artSize, mediaRect.top + cardPad + artSize);
        paint.setColor(0xFF1DB954);
        c.drawRoundRect(artRect, 8f, 8f, paint);

        float textL = artRect.right + 8f;
        float textR = mediaRect.right - cardPad;
        if (textR - textL >= 20f) {
            paint.setColor(0xFFE2E8F0);
            tmpRect.set(textL, artRect.top + 3f, textL + (textR - textL) * 0.85f, artRect.top + 8f);
            c.drawRoundRect(tmpRect, 2.5f, 2.5f, paint);
            paint.setColor(0xFF64748B);
            tmpRect.set(textL, artRect.top + 13f, textL + (textR - textL) * 0.58f, artRect.top + 17f);
            c.drawRoundRect(tmpRect, 2f, 2f, paint);
        }
        float ctrlY = mediaRect.bottom - Math.max(14f, (mediaRect.bottom - artRect.bottom) * 0.46f);
        float playR = clamp(12f * dpToPx, 5f, 11f);
        paint.setColor(0xFFFFFFFF);
        c.drawCircle(mediaRect.centerX(), ctrlY, playR, paint);
        paint.setColor(0xFF94A3B8);
        c.drawCircle(mediaRect.centerX() - playR * 2.3f, ctrlY, playR * 0.42f, paint);
        c.drawCircle(mediaRect.centerX() + playR * 2.3f, ctrlY, playR * 0.42f, paint);

        paint.setColor(0xFF18202E);
        c.drawRoundRect(quickRect, 12f, 12f, paint);
        float qIconR = clamp(14f * dpToPx, 6f, 13f);
        paint.setColor(0xFF334155);
        c.drawCircle(quickRect.left + cardPad + qIconR, quickRect.centerY(), qIconR, paint);
        float qBarL = quickRect.left + cardPad + qIconR * 2f + 10f;
        float qBarR = quickRect.right - cardPad;
        if (qBarR - qBarL >= 18f) {
            paint.setColor(0xFFCBD5E1);
            tmpRect.set(qBarL, quickRect.centerY() - 7f, qBarL + (qBarR - qBarL) * 0.75f, quickRect.centerY() - 2f);
            c.drawRoundRect(tmpRect, 2.5f, 2.5f, paint);
            paint.setColor(0xFF64748B);
            tmpRect.set(qBarL, quickRect.centerY() + 3f, qBarL + (qBarR - qBarL) * 0.50f, quickRect.centerY() + 7f);
            c.drawRoundRect(tmpRect, 2f, 2f, paint);
        }

        c.restore();

        // Telemetry & Mode Card (20, 440, 592, 92)
        telemetryBg.draw(c);
        String pillLabel = sideDock
                ? (dockRight ? "SIDE RAIL \u00b7 RIGHT" : "SIDE RAIL \u00b7 LEFT")
                : "BOTTOM DOCK";
        int pillFg = sideDock ? t.green : t.amber;
        int pillFill = sideDock ? t.greenSoft : Theme.alpha(t.amber, t.night ? 0.24f : 0.16f);
        float pillW = pillPaint.measureText(pillLabel) + 34f;
        pillRect.set(34f, 454f, 34f + pillW, 482f);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(pillFill);
        c.drawRoundRect(pillRect, 14f, 14f, paint);
        paint.setColor(pillFg);
        c.drawCircle(pillRect.left + 14f, pillRect.centerY(), 3.5f, paint);
        pillPaint.setColor(pillFg);
        c.drawText(pillLabel, pillRect.left + 23f, pillRect.centerY() + 4.5f, pillPaint);

        c.drawText(cachedMetric, 596f, 473f, metricPaint);
        c.drawText(cachedHelper, 34f, 514f, helperPaint);
    }

    private void drawDrawerDots(Canvas c, float cx, float cy, float step) {
        paint.setColor(0xFFE2E8F0);
        for (int row = -1; row <= 1; row++) {
            for (int col = -1; col <= 1; col++) {
                c.drawCircle(cx + col * step, cy + row * step, 1.4f, paint);
            }
        }
    }

    private void drawControlsLabels(Canvas c) {
        c.drawText("UI Scale", 16f, 30f, secPaint);
        c.drawText(cachedDpiText, 310f, 30f, dpiValPaint);
        c.drawText("120 \u00b7 Smaller", 16f, 98f, capLeftPaint);
        c.drawText("Larger \u00b7 320", 310f, 98f, capRightPaint);

        paint.setStyle(Paint.Style.FILL);
        paint.setColor(t.hairline);
        c.drawRect(16f, 164f, 310f, 165f, paint);

        c.drawText("App Dock", 16f, 190f, secPaint);
        c.drawText(cachedDockHint, 310f, 190f, hintRightPaint);
        c.drawRect(16f, 260f, 310f, 261f, paint);

        c.drawText("Resolution", 16f, 286f, secPaint);
        c.drawText(cachedResHint, 310f, 286f, hintRightPaint);
        c.drawRect(16f, 356f, 310f, 357f, paint);

        c.drawText("Frame Rate", 16f, 382f, secPaint);
        c.drawText(cachedFpsHint, 310f, 382f, hintRightPaint);
    }

    private final class DpiSlider extends View {
        private static final float PAD_X = 12f;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF track = new RectF();
        private final RectF marker = new RectF();
        private final int touchSlop;
        private float displayDensity = DEFAULT_DPI;
        private float thumbScale = 1f;
        private float downX;
        private boolean movedPastSlop;
        private boolean pendingEmit;
        private int tapTarget = DEFAULT_DPI;
        private ValueAnimator tapAnim, scaleAnim;
        boolean dragging;

        DpiSlider(Context c) {
            super(c);
            touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
            setClickable(true);
        }

        int targetOrCurrentDensity() {
            return (tapAnim != null && tapAnim.isRunning()) ? tapTarget : density;
        }

        void syncToDensity(boolean immediate) {
            if (immediate || !isAttachedToWindow() || !isShown()) {
                pendingEmit = false;
                cancelTapAnim();
                displayDensity = density;
                tapTarget = density;
                invalidate();
                return;
            }
            animateDisplayTo(density, false);
        }

        void glideToDensity(int targetDpi, boolean emitOnEnd) {
            int clamped = clampSnapped(targetDpi);
            if (!isAttachedToWindow() || !isShown()) {
                pendingEmit = false;
                cancelTapAnim();
                displayDensity = clamped;
                tapTarget = clamped;
                density = clamped;
                updateCachedStrings();
                controlsCard.invalidate();
                sheet.invalidate();
                invalidate();
                if (emitOnEnd) emit();
                return;
            }
            animateDisplayTo(clamped, emitOnEnd);
        }

        private void cancelTapAnim() {
            if (tapAnim != null) {
                tapAnim.cancel();
                tapAnim = null;
            }
        }

        private void animateThumbScale(float to, long ms) {
            if (scaleAnim != null) {
                scaleAnim.cancel();
                scaleAnim = null;
            }
            if (!isAttachedToWindow() || !isShown()) {
                thumbScale = to;
                invalidate();
                return;
            }
            if (Math.abs(thumbScale - to) < 0.005f) {
                thumbScale = to;
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(thumbScale, to);
            a.setDuration(ms);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(anim -> {
                thumbScale = (float) anim.getAnimatedValue();
                invalidate();
            });
            a.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    if (scaleAnim == a) scaleAnim = null;
                }
            });
            scaleAnim = a;
            a.start();
        }

        private void animateDisplayTo(float target, boolean emitOnEnd) {
            int targetInt = clampSnapped(target);
            if (tapAnim != null && tapAnim.isRunning() && tapTarget == targetInt) {
                if (emitOnEnd) pendingEmit = true;
                return;
            }
            cancelTapAnim();
            tapTarget = targetInt;
            pendingEmit = emitOnEnd;
            if (Math.abs(displayDensity - targetInt) < 0.1f) {
                displayDensity = targetInt;
                density = targetInt;
                updateCachedStrings();
                controlsCard.invalidate();
                sheet.invalidate();
                invalidate();
                if (pendingEmit) {
                    pendingEmit = false;
                    emit();
                }
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(displayDensity, targetInt);
            a.setDuration(200L);
            a.setInterpolator(Ui.OUT);
            a.addUpdateListener(anim -> {
                displayDensity = (float) anim.getAnimatedValue();
                int stepped = clampSnapped(displayDensity);
                if (stepped != density) {
                    density = stepped;
                    updateCachedStrings();
                    controlsCard.invalidate();
                    sheet.invalidate();
                }
                invalidate();
            });
            a.addListener(new AnimatorListenerAdapter() {
                private boolean canceled;
                @Override public void onAnimationCancel(Animator animation) { canceled = true; }
                @Override public void onAnimationEnd(Animator animation) {
                    if (tapAnim == a) tapAnim = null;
                    if (!canceled) {
                        displayDensity = targetInt;
                        if (targetInt != density) {
                            density = targetInt;
                            updateCachedStrings();
                            controlsCard.invalidate();
                            sheet.invalidate();
                        }
                        invalidate();
                        if (pendingEmit) {
                            pendingEmit = false;
                            emit();
                        }
                    }
                }
            });
            tapAnim = a;
            a.start();
        }

        void finishSelection() {
            boolean shouldEmit = pendingEmit || dragging;
            boolean finishTap = tapAnim != null;
            dragging = false;
            pendingEmit = false;
            cancelTapAnim();
            if (scaleAnim != null) {
                scaleAnim.cancel();
                scaleAnim = null;
            }
            thumbScale = 1f;
            if (shouldEmit) {
                if (finishTap) density = tapTarget;
                displayDensity = density;
                updateCachedStrings();
                invalidate();
                emit();
            }
        }

        @Override protected void onDetachedFromWindow() {
            finishSelection();
            super.onDetachedFromWindow();
        }

        @Override public boolean onTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    dragging = true;
                    pendingEmit = false;
                    downX = ev.getX();
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    animateThumbScale(1.125f, 120L);
                    float usable = Math.max(1f, getWidth() - 2f * PAD_X);
                    float knobX = PAD_X + ((displayDensity - MIN_DPI) / (MAX_DPI - MIN_DPI)) * usable;
                    if (Math.abs(downX - knobX) <= 26f) {
                        movedPastSlop = true;
                        cancelTapAnim();
                        updateFromX(downX);
                    } else {
                        movedPastSlop = false;
                        int target = snappedAtX(downX);
                        animateDisplayTo(target, false);
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (dragging) {
                        if (!movedPastSlop && Math.abs(ev.getX() - downX) > touchSlop) {
                            movedPastSlop = true;
                            pendingEmit = false;
                            cancelTapAnim();
                            updateFromX(ev.getX());
                        } else if (movedPastSlop) {
                            updateFromX(ev.getX());
                        }
                        return true;
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    animateThumbScale(1f, 140L);
                    if (dragging) {
                        dragging = false;
                        if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            if (movedPastSlop) {
                                updateFromX(ev.getX());
                                emit();
                            } else {
                                int target = snappedAtX(ev.getX());
                                animateDisplayTo(target, true);
                            }
                        } else {
                            cancelTapAnim();
                            displayDensity = density;
                            emit();
                        }
                        invalidate();
                        return true;
                    }
                    return true;
                default:
                    return super.onTouchEvent(ev);
            }
        }

        private int snappedAtX(float x) {
            float usable = Math.max(1f, getWidth() - 2f * PAD_X);
            float frac = clamp((x - PAD_X) / usable, 0f, 1f);
            return clampSnapped(MIN_DPI + frac * (MAX_DPI - MIN_DPI));
        }

        private int clampSnapped(float raw) {
            int snapped = Math.round(raw / 5f) * 5;
            return Math.max(MIN_DPI, Math.min(MAX_DPI, snapped));
        }

        private void updateFromX(float x) {
            int snapped = snappedAtX(x);
            displayDensity = snapped;
            tapTarget = snapped;
            if (snapped != density) {
                density = snapped;
                updateCachedStrings();
                controlsCard.invalidate();
                sheet.invalidate();
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth();
            float cy = getHeight() / 2f;
            float left = PAD_X;
            float right = w - PAD_X;
            float usable = Math.max(1f, right - left);
            float frac = clamp((displayDensity - MIN_DPI) / (MAX_DPI - MIN_DPI), 0f, 1f);
            float knobX = left + frac * usable;

            track.set(left, cy - 4f, right, cy + 4f);
            p.setColor(t.fill);
            c.drawRoundRect(track, 4f, 4f, p);

            track.set(left, cy - 4f, knobX, cy + 4f);
            p.setColor(t.accent);
            c.drawRoundRect(track, 4f, 4f, p);

            float thresholdDpi = clamp(resWidthPx() * 160f / RAIL_THRESHOLD_DP, MIN_DPI, MAX_DPI);
            float thX = left + ((thresholdDpi - MIN_DPI) / (MAX_DPI - MIN_DPI)) * usable;
            boolean sideDock = (resWidthPx() * 160f / density) >= RAIL_THRESHOLD_DP;
            p.setColor(sideDock ? t.green : t.amber);
            marker.set(thX - 1.5f, cy - 9f, thX + 1.5f, cy + 9f);
            c.drawRoundRect(marker, 1.5f, 1.5f, p);

            float r = 12f * thumbScale;
            p.setColor(0x28000000);
            c.drawCircle(knobX, cy + 1f, r + 2f, p);
            p.setColor(0xFFFFFFFF);
            c.drawCircle(knobX, cy, r, p);
            p.setColor(t.accent);
            c.drawCircle(knobX, cy, 5f, p);
        }
    }
}
