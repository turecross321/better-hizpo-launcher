package dev.hizpo.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.view.View;

/**
 * Sleek translucent thermal warning pill on the launcher Home page.
 * Shows only when peak SoC temperature enters {@link ThermalMonitor.Level#THROTTLING} (>= 75 °C)
 * or {@link ThermalMonitor.Level#HOT} (>= 88 °C), and only invalidates when the rounded degree or
 * severity state actually changes (zero per-frame invalidations or allocations).
 */
final class ThermalPillView extends View implements Theme.Themed {
    static final int HEIGHT = 40;
    static final int RIGHT_X = 652;
    static final int TOP_Y = 18;
    private static final int MIN_WIDTH = 148;
    private static final int MAX_WIDTH = 240;

    private final CardDrawable card = new CardDrawable(20f);
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF pressRect = new RectF();
    private final TextPaint tempPaint = Ui.text(Ui.BOLD, 13.5f);
    private final TextPaint statusPaint = Ui.text(Ui.MEDIUM, 13.5f);
    private final Drawable icon;

    private Theme theme = Theme.DAY;
    private int shownTempC = Integer.MIN_VALUE;
    private ThermalMonitor.Level shownLevel = ThermalMonitor.Level.COOL;
    private String tempText = "";
    private String statusText = "";
    private float tempW;
    private float baselineY;
    private int desiredW = MIN_WIDTH;
    private int badgeFill, fgColor, statusColor, pressOverlay;

    ThermalPillView(Context c) {
        super(c);
        tempPaint.setFontFeatureSettings("tnum");
        icon = c.getDrawable(R.drawable.ic_thermometer).mutate();
        Paint.FontMetrics fm = tempPaint.getFontMetrics();
        baselineY = HEIGHT * 0.5f - (fm.ascent + fm.descent) * 0.5f;
        Ui.press(this);
        setClickable(true);
        setVisibility(GONE);
        applyTheme(Theme.DAY);
    }

    @Override public boolean hasOverlappingRendering() {
        return false;
    }

    static String formatTemp(int roundedTempC) {
        return roundedTempC + "\u00b0C";
    }

    static String formatStatusSuffix(ThermalMonitor.Level level) {
        if (level == null || level.pillStatus.isEmpty()) return "";
        return " \u00b7 " + level.pillStatus;
    }

    /**
     * Updates the displayed temperature and severity level. Returns {@code true} only if the
     * visible text or severity changed (and invalidates once).
     */
    boolean update(int roundedTempC, ThermalMonitor.Level level) {
        ThermalMonitor.Level nextLevel = level == null ? ThermalMonitor.Level.COOL : level;
        if (roundedTempC == shownTempC && nextLevel == shownLevel) return false;
        shownTempC = roundedTempC;
        shownLevel = nextLevel;
        tempText = formatTemp(roundedTempC);
        statusText = formatStatusSuffix(nextLevel);
        tempW = tempPaint.measureText(tempText);
        float statusW = statusText.isEmpty() ? 0f : statusPaint.measureText(statusText);
        desiredW = Math.max(MIN_WIDTH, Math.min(MAX_WIDTH, Math.round(42f + tempW + statusW + 15f)));
        setContentDescription("Thermal warning " + tempText + statusText);
        applyColors();
        invalidate();
        return true;
    }

    int desiredWidth() {
        return desiredW;
    }

    @Override public void applyTheme(Theme t) {
        theme = t;
        applyColors();
        invalidate();
    }

    private void applyColors() {
        Theme t = theme;
        boolean hot = shownLevel == ThermalMonitor.Level.HOT;
        int accent = hot ? t.red : t.amber;
        fgColor = hot
                ? (t.night ? t.red : 0xFFD92B2B)
                : (t.night ? t.amber : 0xFFC86D00);
        statusColor = t.ink;
        int tintedSurface = Theme.over(Theme.alpha(accent, t.night ? 0.22f : 0.14f), t.surface);
        int fill = Theme.alpha(tintedSurface, t.night ? 0.90f : 0.93f);
        int border = Theme.alpha(accent, t.night ? 0.72f : 0.54f);
        badgeFill = Theme.alpha(accent, t.night ? 0.22f : 0.15f);
        pressOverlay = Theme.alpha(accent, t.night ? 0.18f : 0.12f);

        card.theme(t).fill(fill).border(border);
        tempPaint.setColor(fgColor);
        statusPaint.setColor(statusColor);
        icon.setTint(fgColor);
    }

    @Override public void setPressed(boolean pressed) {
        boolean was = isPressed();
        super.setPressed(pressed);
        if (was != pressed) invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        card.setBounds(0, 0, w, h);
        pressRect.set(0f, 0f, w, h);
    }

    @Override protected void onDraw(Canvas c) {
        card.draw(c);
        if (isPressed()) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressOverlay);
            c.drawRoundRect(pressRect, 20f, 20f, paint);
        }
        // Soft circular icon badge
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(badgeFill);
        c.drawCircle(20f, 20f, 13f, paint);
        icon.setBounds(11, 11, 29, 29);
        icon.draw(c);

        // Temperature + status text
        float textX = 40f;
        c.drawText(tempText, textX, baselineY, tempPaint);
        if (!statusText.isEmpty()) {
            c.drawText(statusText, textX + tempW, baselineY, statusPaint);
        }
    }
}
